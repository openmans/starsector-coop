package coop.fleet;

import coop.util.CoopLog;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Guest-side registry of NPC fleet mirrors keyed by host {@code coopFleetId} (Phase 9). Reconciles
 * idempotently against the full {@code NPC_FLEET_SET} (create mirrors present in the host set but
 * missing locally; dispose mirrors absent from the host set) and routes {@code NPC_FLEET_MOTION}
 * records to the matching mirror. Re-applying the same set is a no-op.
 *
 * <p>The mirror factory is injected so the reconcile logic can be unit-tested without the engine; in
 * production it creates {@link CoopFleetMirror} instances.
 *
 * <h2>Phase 15: the post-battle resurrection window</h2>
 * The guest fights a <em>mirror</em>, so a fleet it destroys dies locally while the host's set still
 * reports it alive at full strength. Between the guest's battle ending and the host rebroadcasting a
 * reconciled {@code NPC_FLEET_SET} there is a real window — the encounter dialog's recovery/salvage
 * screens, the {@code BATTLE_RESULT} round trip, the host's 1 s set cadence — in which any set
 * arriving for an unrelated reason would call {@code applySnapshot} and cheerfully <em>recreate the
 * fleet the player just killed</em>, at full roster.
 *
 * <p>The fix is a per-fleet freeze. {@link #markPendingReconcile} is called the moment the battle
 * ends (from the battle bridge's concluded hook, before the result is even built) and, while the mark
 * stands, {@link #applySet} skips {@code applySnapshot} for that id without disposing its entry. The
 * mark is released the first time any of these happens:
 * <ul>
 *   <li>the id is <b>absent</b> from an incoming set — the host confirmed the kill, so the entry is
 *       disposed like any other departure;</li>
 *   <li>the id arrives with <b>strictly fewer ships and no new hulls</b> ({@link #isLossReconciliation})
 *       — the host applied the reported post-battle losses, so this snapshot is the truth and is
 *       applied;</li>
 *   <li>{@link #PENDING_RECONCILE_TIMEOUT_MILLIS} elapses since the <em>last</em> mark — the result
 *       was lost (disconnect), and the host's authoritative state legitimately resurrects the
 *       unreported kill, exactly as the Phase 14 disconnect rule says it should. A freeze can never
 *       become permanent divergence. The battle bridge re-marks on a ~2 s cadence for as long as the
 *       fight and then the post-battle dialog actually last (a player can browse salvage for
 *       minutes), so in practice the timeout only starts counting once the bridge stops renewing —
 *       i.e. once the result has been sent or genuinely abandoned. The timeout is checked
 *       <b>every frame</b> by {@link #expirePendingReconcile} rather than only when the next set
 *       happens to arrive: the host sends {@code NPC_FLEET_SET} only when its structural hash
 *       changes, so a freeze whose release depended on set arrival could outlive the timeout
 *       indefinitely. On expiry the mark is dropped and the most recent snapshot the freeze skipped
 *       (if any) is applied, so the mirror lands on the host's state immediately instead of waiting
 *       for the host's set to change.</li>
 * </ul>
 *
 * <p><b>Why "fewer ships and no new hulls" and not "a different hash" (fix, live 2026-12-10).</b> The
 * release test used to be any changed {@code fleetHash}, on the reading that a changed hash means the
 * host reconciled. It does not: the structural hash carries variant ids, d-mods and hullmods, and
 * vanilla <em>inflates</em> an NPC fleet the moment a player fleet commits to an encounter with it
 * ({@code DefaultFleetInflater} autofits every ship onto a new variant). That flip is a changed hash
 * with the same ships in it, so a guest that killed a host fleet had its freeze released by the
 * post-battle {@code NPC_FLEET_SET} backlog and the mirror recreated at full strength — the kill
 * became a full-roster "survivor" in the {@code BATTLE_RESULT}, so the host despawned nothing
 * ({@code despawned=0}) and the next set rebroadcast the fleet again. A reconciliation of losses can
 * only ever <em>remove</em> ships, and inflation never changes a hull id, so a strictly smaller hull
 * multiset is the only snapshot that proves the host applied this battle. Anything else keeps the
 * freeze standing, which is what makes "destroyed is final, the set only ever shrinks it" true on
 * this side of the wire too.
 *
 * <p>The freeze costs nothing visually: the 10 Hz {@code NPC_FLEET_MOTION} datagrams are deliberately
 * <em>not</em> gated by it, and they carry position/velocity without touching the roster, so a
 * surviving mirror keeps moving normally while its roster waits. A destroyed mirror has no fleet left
 * for motion to drive and its {@code applyMotion} no-ops on its own.
 *
 * <h2>2026-09-13: the open-encounter-dialog hold</h2>
 * A second, unrelated window needs the same treatment, for the opposite reason: not "the host has not
 * caught up" but "the host caught up at the worst possible instant". When an NPC fleet engages the
 * guest, vanilla inflates that fleet on the host as it commits to the encounter, so its structural
 * {@code fleetHash} changes <em>while the guest's encounter dialog is opening</em>. The guest then
 * tore down and rebuilt the mirror's roster underneath the open dialog, and the dialog — which is
 * holding a reference to the fleet it opened on, and which keeps the world paused — showed every ship
 * at 0% CR. {@link CoopFleetMirror#syncRosterNow} makes the rebuilt roster read correctly, and
 * {@code CoopNpcFleetReplicator} stops the host-side hash flip at the source; this hold is the third
 * leg, and the only one that covers <em>any</em> structural change arriving mid-dialog, whatever
 * caused it.
 *
 * <p>The rule is narrow: while the local player's interaction target is a mirror, only that one
 * mirror holds, only snapshots whose {@code fleetHash} differs from the last applied one hold
 * (health/CR/hull/position updates still land, because they are what keeps the dialog honest), and
 * the hold breaks after {@link #DIALOG_HOLD_CAP_MILLIS} whatever the dialog is doing. The latest held
 * snapshot is applied when the dialog closes, so a mirror can never be left behind the host.
 *
 * <h2>R13: a set is authoritative for its scope, not for the whole world</h2>
 * The host sends the fleets of the cells its two players are in, named by the frame's {@code scope}
 * (a location id per cell; see {@link CoopNpcFleetSetSnapshot#scope()}). Reconcile therefore has to
 * answer two different questions with the same walk:
 * <ul>
 *   <li><b>present in the frame</b> — apply, as always;</li>
 *   <li><b>absent from the frame</b> — dispose only if the mirror belongs to a location the frame is
 *       authoritative for ({@link #isDisposableByScope}). Every other mirror is left exactly as it
 *       is: frozen at its last replicated state, which is the documented R13 behaviour for a system
 *       no player is in, and the reason shrinking the payload did not delete the rest of the
 *       guest's world on the first scoped frame.</li>
 * </ul>
 *
 * <p>The mirror's cell is the {@code locationId} of the last snapshot applied to it, which is also
 * the only thing that could have moved it between cells. A frame with no scope (a pre-R13 sender, or
 * a host that cannot read either player's location) stays authoritative for the whole world, which
 * is exactly this registry's pre-R13 behaviour — absence-means-dispose, unchanged.
 *
 * <h2>This wave: an increment is authoritative only for what it names</h2>
 * A frame may carry {@link CoopNpcFleetSetSnapshot#delta()}, in which case its fleet list is the ids
 * that arrived or whose content moved and the group names the ids that left. Reconcile then does
 * exactly two things: apply the entries it carries (the same per-fleet path a whole set uses, hold
 * rules included) and dispose the ids the group names. The absence-means-dispose walk is
 * <b>skipped entirely</b> — under an increment, a mirror the frame did not mention is what the sender
 * says it is, not a fleet the host lost. A named id that the frame also carried is not a departure,
 * and a named id with no mirror is a no-op, so a re-sent group cannot fail.
 */
public final class CoopFleetMirrorRegistry {

    /**
     * How long a mirror may stay frozen after the battle bridge's <em>last</em> re-mark. The bridge
     * renews the mark on a ~2 s cadence through the whole fight and the post-battle dialog, so this
     * does not need to outlast a slow salvage screen — it only needs to cover the {@code
     * BATTLE_RESULT} round trip after the dialog closes, with a wide margin for a lost result
     * (disconnect) to thaw into the documented Phase 14 resurrection behavior.
     */
    static final long PENDING_RECONCILE_TIMEOUT_MILLIS = 60000L;

    /**
     * The safety cap on the open-dialog structural hold (2026-09-13). A dialog the player leaves open
     * — walked away from the keyboard mid-encounter — must not be able to pin a mirror off the host's
     * state indefinitely; five minutes is far longer than any encounter dialog and far shorter than
     * "forever". On expiry the held snapshot applies exactly as it would on close.
     */
    static final long DIALOG_HOLD_CAP_MILLIS = 300_000L;

    private final Supplier<? extends CoopNpcMirror> mirrorFactory;
    private final LongSupplier clockMillis;
    private final Map<String, CoopNpcMirror> mirrors = new LinkedHashMap<>();
    /** The {@code fleetHash} of the last snapshot actually applied per fleet (freeze release test). */
    private final Map<String, String> lastAppliedHash = new HashMap<>();
    /**
     * The hull multiset of the last snapshot actually applied, per fleet: the freeze's release test
     * ({@link #isLossReconciliation}) needs the pre-battle ships, not just their hash, because a
     * hash also moves when vanilla re-fits the fleet and the ships stay the same.
     */
    private final Map<String, List<String>> lastAppliedHulls = new HashMap<>();
    /**
     * The cell each mirror belongs to: the {@code locationId} of the last snapshot applied to it
     * (R13). This is what {@link #isDisposableByScope} reads, so a scoped frame can dispose the fleets
     * of its own cells without touching any other cell's mirrors.
     */
    private final Map<String, String> mirrorLocationId = new HashMap<>();
    private final Map<String, PendingReconcile> pendingReconcile = new LinkedHashMap<>();
    /** The mirror the local player's open dialog is interacting with, or null. One at a time. */
    private String dialogMirrorId;
    private long dialogHoldStartedAtMillis;
    private CoopNpcFleetSnapshot dialogDeferredSnapshot;
    private double dialogDeferredSampleTimeSeconds;
    /** Guards the "rebuild held" line so a 1 Hz set cadence cannot flood the log through a dialog. */
    private String dialogHeldLoggedHash;

    public CoopFleetMirrorRegistry() {
        this(CoopFleetMirror::new);
    }

    public CoopFleetMirrorRegistry(Supplier<? extends CoopNpcMirror> mirrorFactory) {
        this(mirrorFactory, System::currentTimeMillis);
    }

    public CoopFleetMirrorRegistry(Supplier<? extends CoopNpcMirror> mirrorFactory,
                                   LongSupplier clockMillis) {
        this.mirrorFactory = Objects.requireNonNull(mirrorFactory, "mirrorFactory");
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
    }

    /**
     * Reconciles the local mirror set against the host's authoritative set. Idempotent.
     * {@code sampleTimeSeconds} (Phase 29 M1) stamps each entry's position/velocity into its mirror's
     * interpolation buffer — the set rides TCP, so the stamp comes from the message payload rather
     * than a datagram section.
     */
    public void applySet(CoopNpcFleetSetSnapshot set, double sampleTimeSeconds) {
        applySet(set, sampleTimeSeconds, clockMillis.getAsLong());
    }

    /** Clock-injected form (see {@link #applySet(CoopNpcFleetSetSnapshot, double)}); tests drive this one. */
    public void applySet(CoopNpcFleetSetSnapshot set, double sampleTimeSeconds, long nowMillis) {
        Objects.requireNonNull(set, "set");

        Set<String> incoming = new java.util.HashSet<>();
        for (CoopNpcFleetSnapshot snapshot : set.fleets()) {
            incoming.add(snapshot.coopFleetId());
            applyFleet(snapshot, sampleTimeSeconds, nowMillis);
        }

        if (set.hasDelta()) {
            // An increment is authoritative only for what it names: the fleets it carried were just
            // applied, the ids it lists are gone, and every other mirror is exactly what the sender
            // says it is — unchanged. Running the whole-set walk here would dispose the entire cell
            // the frame did not repeat, which is the one reading an increment must never be given.
            applyIncrement(set, incoming);
            pendingReconcile.keySet().retainAll(mirrors.keySet());
            return;
        }

        // Dispose mirrors the host no longer reports — within the frame's scope only (R13).
        List<String> removed = new ArrayList<>();
        for (String id : mirrors.keySet()) {
            if (incoming.contains(id)) {
                continue;
            }
            if (!isDisposableByScope(mirrorLocationId.get(id), set.scope())) {
                continue;
            }
            removed.add(id);
        }
        for (String id : removed) {
            disposeMirror(id);
        }
        pendingReconcile.keySet().retainAll(mirrors.keySet());
    }

    /** Applies one fleet's entry: the per-fleet half of a whole set, unchanged by the delta path. */
    private void applyFleet(CoopNpcFleetSnapshot snapshot, double sampleTimeSeconds, long nowMillis) {
        String id = snapshot.coopFleetId();
        PendingReconcile pending = pendingReconcile.get(id);
        if (pending != null) {
            if (deferSnapshot(pending, snapshot, nowMillis)) {
                // Frozen: the local battle changed this fleet and the host has not caught up yet.
                // Keep the snapshot (replacing any older deferred one) so the timeout has
                // something to apply if the host never sends another set.
                pendingReconcile.put(id, new PendingReconcile(pending.markHash(),
                        pending.markHulls(), pending.markedAtMillis(), snapshot,
                        sampleTimeSeconds));
                return;
            }
            pendingReconcile.remove(id);
            CoopLog.debug(CoopFleetMirrorRegistry.class, "Coop mirror released from post-battle"
                    + " freeze coopFleetId=" + id + " fleetHash=" + snapshot.fleetHash()
                    + " ships=" + snapshot.members().size());
        }
        if (shouldHoldForDialog(dialogMirrorId, dialogHoldStartedAtMillis, id,
                lastAppliedHash.get(id), snapshot.fleetHash(), nowMillis)) {
            // The player is standing in an encounter dialog on this exact mirror and the host
            // just changed its roster. Rebuilding now empties every member's crew composition
            // under the open dialog and the paused world never syncs it back, so the dialog reads
            // 0% CR for every ship. Keep the newest snapshot and apply it on close.
            dialogDeferredSnapshot = snapshot;
            dialogDeferredSampleTimeSeconds = sampleTimeSeconds;
            if (!Objects.equals(dialogHeldLoggedHash, snapshot.fleetHash())) {
                dialogHeldLoggedHash = snapshot.fleetHash();
                CoopLog.info(CoopFleetMirrorRegistry.class, "Coop mirror roster rebuild held"
                        + " while the player's dialog is open coopFleetId=" + id
                        + " fleetHash=" + snapshot.fleetHash());
            }
            return;
        }
        CoopNpcMirror mirror = mirrors.get(id);
        if (mirror == null) {
            mirror = Objects.requireNonNull(mirrorFactory.get(), "mirrorFactory.get()");
            mirrors.put(id, mirror);
        }
        mirror.applySnapshot(snapshot, sampleTimeSeconds);
        lastAppliedHash.put(id, snapshot.fleetHash());
        lastAppliedHulls.put(id, hullsOf(snapshot));
        mirrorLocationId.put(id, snapshot.locationId());
    }

    /**
     * Drops the ids an increment names. A named id that the frame also carried (a fleet re-sent
     * because its content moved) is not a departure; an id with no mirror is a no-op, so a duplicated
     * or re-ordered group cannot fail. Only the named ids are disposed — everything else the cell
     * holds is left alone by construction, which is the whole point of the increment.
     */
    private void applyIncrement(CoopNpcFleetSetSnapshot set, Set<String> incoming) {
        for (String id : set.delta().removed()) {
            if (incoming.contains(id)) {
                continue;
            }
            if (!mirrors.containsKey(id)) {
                continue;
            }
            disposeMirror(id);
        }
    }

    /**
     * Removes one mirror and everything the registry remembers about it. The four bookkeeping maps are
     * what a later frame reads (the freeze release test, the dialog hold, and the R13 scope check), so
     * a disposed id that left one of them behind would be a stale answer rather than a leak.
     */
    private void disposeMirror(String id) {
        CoopNpcMirror mirror = mirrors.remove(id);
        pendingReconcile.remove(id);
        lastAppliedHash.remove(id);
        lastAppliedHulls.remove(id);
        mirrorLocationId.remove(id);
        if (id.equals(dialogMirrorId)) {
            // The host says the fleet is gone: there is nothing left to hold a rebuild for, and
            // keeping the id would let a later mirror reusing it inherit the hold.
            dialogMirrorId = null;
            dialogHoldStartedAtMillis = 0L;
            dialogDeferredSnapshot = null;
            dialogDeferredSampleTimeSeconds = 0.0;
            dialogHeldLoggedHash = null;
        }
        if (mirror != null) {
            mirror.dispose();
        }
    }

    /**
     * Whether a mirror the incoming frame did not mention may be disposed (R13).
     *
     * <p>A frame with no scope is authoritative for the whole world — the pre-R13 rule, unchanged, and
     * the reason an old body still reconciles exactly as it used to. A scoped frame is authoritative
     * only for the locations it names, so an absent mirror outside them is left alone: that is a fleet
     * in a system no player is in, frozen at its last replicated state until someone travels there and
     * a frame for that cell arrives.
     *
     * <p>A mirror with no recorded cell is disposed even under a scope. It cannot have come from a
     * scoped frame (those only carry fleets whose location is in the scope), so it is a leftover from
     * before this rule existed or from a snapshot whose location the engine could not answer — and
     * keeping it would be an unreferenced mirror nothing would ever update again.
     */
    static boolean isDisposableByScope(String mirrorLocationId, Set<String> scope) {
        if (scope == null || scope.isEmpty()) {
            return true;
        }
        if (mirrorLocationId == null || mirrorLocationId.isEmpty()) {
            return true;
        }
        return scope.contains(mirrorLocationId);
    }

    /**
     * Freezes a mirror the local battle just changed until the host's set reflects the outcome. See
     * the class doc for the release conditions. Re-marking an already-marked fleet only refreshes the
     * clock — the hash and the roster recorded at the first mark are the ones the release test
     * compares against, and any snapshot already deferred by {@link #applySet} is carried over so the
     * timeout still has the host's latest word to apply.
     */
    public void markPendingReconcile(String coopFleetId, long nowMillis) {
        if (coopFleetId == null || coopFleetId.isEmpty() || !mirrors.containsKey(coopFleetId)) {
            return;
        }
        PendingReconcile existing = pendingReconcile.get(coopFleetId);
        String markHash = existing != null ? existing.markHash() : lastAppliedHash.get(coopFleetId);
        List<String> markHulls = existing != null ? existing.markHulls()
                : lastAppliedHulls.getOrDefault(coopFleetId, List.of());
        CoopNpcFleetSnapshot deferred = existing != null ? existing.deferredSnapshot() : null;
        double deferredSample = existing != null ? existing.deferredSampleTimeSeconds() : 0.0;
        pendingReconcile.put(coopFleetId, new PendingReconcile(markHash == null ? "" : markHash,
                markHulls, nowMillis, deferred, deferredSample));
        if (existing == null) {
            // Only the first mark is worth a line: the freeze is refreshed on the battle's status
            // cadence so a long fight cannot outlive its wall-clock timeout.
            CoopLog.info(CoopFleetMirrorRegistry.class, "Coop mirror frozen pending host battle"
                    + " reconciliation coopFleetId=" + coopFleetId + " ships=" + markHulls.size());
        }
    }

    /**
     * Whether {@link #applySet} must keep skipping this fleet's snapshot.
     *
     * <p>The equal-hash answer is the cheap, common one and allocates nothing; the interesting case is
     * a changed hash, which is delegated to {@link #shouldDeferReassert} with both hull multisets
     * built lazily — only a hash that actually moved pays for it.
     */
    private static boolean deferSnapshot(PendingReconcile pending, CoopNpcFleetSnapshot snapshot,
                                         long nowMillis) {
        if (Objects.equals(normalizeHash(pending.markHash()), normalizeHash(snapshot.fleetHash()))) {
            return nowMillis - pending.markedAtMillis() < PENDING_RECONCILE_TIMEOUT_MILLIS;
        }
        return shouldDeferReassert(pending.markHash(), pending.markHulls(), pending.markedAtMillis(),
                snapshot.fleetHash(), hullsOf(snapshot), nowMillis);
    }

    /**
     * The freeze predicate, pure so it can be unit-tested: keep skipping this fleet's snapshots while
     * the mark is inside its timeout <em>and</em> the host has not reported a genuine post-battle loss.
     *
     * <p>A changed {@code fleetHash} is <b>not</b> evidence of a reconciled battle. Vanilla inflates
     * an NPC fleet when a player commits to an encounter with it, which re-fits every ship onto a new
     * variant and moves the structural hash while the roster is untouched; releasing the freeze on
     * that is exactly how a killed fleet came back at full strength (live, 2026-12-10). Only
     * {@link #isLossReconciliation} — strictly fewer ships, every remaining hull one the marked roster
     * already had — proves the host removed what this client destroyed.
     *
     * @param markHash         the fleet hash recorded at the first mark
     * @param markHulls        the marked roster's hull ids (see {@link #hullsOf})
     * @param markedAtMillis   when the mark was last refreshed
     * @param incomingHash     the hash of the snapshot being considered
     * @param incomingHulls    that snapshot's hull ids
     * @param nowMillis        the pump's wall clock
     */
    static boolean shouldDeferReassert(String markHash, List<String> markHulls, long markedAtMillis,
                                       String incomingHash, List<String> incomingHulls,
                                       long nowMillis) {
        if (nowMillis - markedAtMillis >= PENDING_RECONCILE_TIMEOUT_MILLIS) {
            return false;
        }
        if (Objects.equals(normalizeHash(markHash), normalizeHash(incomingHash))) {
            return true;
        }
        return !isLossReconciliation(markHulls, incomingHulls);
    }

    /**
     * True when {@code incoming} is exactly {@code marked} minus ships: strictly fewer members and
     * every remaining hull one the marked roster already carried.
     *
     * <p>Hull ids, not variant ids, on purpose: {@code DefaultFleetInflater} autofits a fleet onto
     * new variants (including D-hulled ones of the same hull) the moment a player fleet comes near,
     * while a hull never changes identity outside a retrofit the wire cannot express anyway. A roster
     * that gained a hull, or swapped one for another, is not a reconciliation of losses and keeps the
     * freeze standing; so does a roster whose size went up (reinforcements are not this battle).
     */
    static boolean isLossReconciliation(List<String> marked, List<String> incoming) {
        if (marked == null || marked.isEmpty() || incoming == null) {
            return false;
        }
        if (incoming.size() >= marked.size()) {
            return false;
        }
        List<String> pool = new ArrayList<>(marked);
        for (String hull : incoming) {
            if (!pool.remove(hull)) {
                return false;
            }
        }
        return true;
    }

    /** One snapshot's hull multiset, sorted so two equal rosters compare equal whatever their order. */
    static List<String> hullsOf(CoopNpcFleetSnapshot snapshot) {
        if (snapshot == null || snapshot.members().isEmpty()) {
            return List.of();
        }
        List<String> hulls = new ArrayList<>(snapshot.members().size());
        for (CoopFleetSnapshot.Member member : snapshot.members()) {
            if (member != null) {
                hulls.add(member.hullId() == null ? "" : member.hullId());
            }
        }
        hulls.sort(null);
        return hulls;
    }

    private static String normalizeHash(String hash) {
        return hash == null ? "" : hash;
    }

    // ---- 2026-09-13: the open-encounter-dialog structural hold ------------------------------------

    /**
     * Tells the registry which mirror (if any) the local player's open interaction dialog is talking
     * to. Driven once per frame by the guest pump, beside the shield pass, from the same "read the
     * sector here so the mirrors stay engine-dumb" rule — the registry never looks at {@code Global}.
     *
     * <p>Note this is deliberately <em>not</em> the value the shield pass gets. That one is null while
     * a dialog owns the screen (by then vanilla drives the encounter and the shield can go back up);
     * this one is the target <em>only</em> while a dialog owns the screen, which is exactly the window
     * a roster rebuild must not land in.
     *
     * <p>Also the hold's expiry tick: a dialog nobody ever closes releases after
     * {@link #DIALOG_HOLD_CAP_MILLIS} anyway.
     *
     * @param dialogInteractionTarget the fleet the open dialog is interacting with, or null when no
     *                                dialog owns the screen
     * @param nowMillis the pump's wall clock for this frame
     */
    public void noteDialogInteraction(Object dialogInteractionTarget, long nowMillis) {
        String targetId = resolveMirrorId(dialogInteractionTarget);
        if (targetId != null && targetId.equals(dialogMirrorId)) {
            if (nowMillis - dialogHoldStartedAtMillis >= DIALOG_HOLD_CAP_MILLIS) {
                releaseDialogHold("cap");
            }
            return;
        }
        if (dialogMirrorId != null) {
            releaseDialogHold("closed");
        }
        if (targetId != null) {
            dialogMirrorId = targetId;
            dialogHoldStartedAtMillis = nowMillis;
        }
    }

    /** The mirror currently shielded from structural rebuilds by an open dialog (tests/diagnostics). */
    public String dialogHeldFleetId() {
        return dialogMirrorId;
    }

    /**
     * The hold predicate, pure like {@link #shouldDeferReassert} beside it: hold only the one mirror
     * the dialog is on, only a snapshot that would actually rebuild the roster (a differing {@code
     * fleetHash}), only while the cap has not run out — and never a mirror that has no roster yet
     * ({@code lastAppliedHash == null}), because holding that one leaves the dialog looking at an
     * empty fleet, which is strictly worse than the rebuild.
     */
    static boolean shouldHoldForDialog(String dialogMirrorId, long dialogHoldStartedAtMillis,
                                       String fleetId, String lastAppliedHash, String incomingHash,
                                       long nowMillis) {
        if (dialogMirrorId == null || !dialogMirrorId.equals(fleetId) || lastAppliedHash == null) {
            return false;
        }
        if (nowMillis - dialogHoldStartedAtMillis >= DIALOG_HOLD_CAP_MILLIS) {
            return false;
        }
        return !Objects.equals(lastAppliedHash, incomingHash == null ? "" : incomingHash);
    }

    /** Drops the hold and applies whatever it was sitting on. {@code reason} only reaches the log. */
    private void releaseDialogHold(String reason) {
        String id = dialogMirrorId;
        CoopNpcFleetSnapshot deferred = dialogDeferredSnapshot;
        double sample = dialogDeferredSampleTimeSeconds;
        dialogMirrorId = null;
        dialogHoldStartedAtMillis = 0L;
        dialogDeferredSnapshot = null;
        dialogDeferredSampleTimeSeconds = 0.0;
        dialogHeldLoggedHash = null;
        if (deferred == null || id == null) {
            return;
        }
        CoopNpcMirror mirror = mirrors.get(id);
        if (mirror == null) {
            return;
        }
        // The post-battle freeze outranks this one whenever both are standing (the player is in the
        // salvage screen of a mirror they just destroyed). That freeze exists to stop a resurrection,
        // and this snapshot predates the battle, so it is handed over rather than applied: the
        // freeze's own release conditions then decide its fate, exactly as if applySet had skipped it.
        PendingReconcile pending = pendingReconcile.get(id);
        if (pending != null) {
            pendingReconcile.put(id, new PendingReconcile(pending.markHash(),
                    pending.markHulls(), pending.markedAtMillis(), deferred, sample));
            CoopLog.info(CoopFleetMirrorRegistry.class, "Coop mirror roster rebuild released ("
                    + reason + ") into the post-battle freeze coopFleetId=" + id);
            return;
        }
        mirror.applySnapshot(deferred, sample);
        lastAppliedHash.put(id, deferred.fleetHash());
        lastAppliedHulls.put(id, hullsOf(deferred));
        CoopLog.info(CoopFleetMirrorRegistry.class, "Coop mirror roster rebuild released ("
                + reason + ") coopFleetId=" + id + " fleetHash=" + deferred.fleetHash());
    }

    /** Which mirror owns this engine fleet, or null. Identity-based; see {@link CoopNpcMirror#isMirrorFleet}. */
    private String resolveMirrorId(Object fleet) {
        if (fleet == null) {
            return null;
        }
        for (Map.Entry<String, CoopNpcMirror> entry : mirrors.entrySet()) {
            if (entry.getValue().isMirrorFleet(fleet)) {
                return entry.getKey();
            }
        }
        return null;
    }

    /**
     * Expires timed-out post-battle freezes on a wall clock instead of on set arrival. Driven once
     * per frame by the guest pump.
     *
     * <p>{@link #shouldDeferReassert} is only consulted from {@link #applySet}, so before this
     * existed the timeout could only fire when the host sent another {@code NPC_FLEET_SET} — and the
     * host sends one only when its structural hash changes. A freeze whose {@code BATTLE_RESULT} was
     * lost, against a host set that then sat unchanged, stayed frozen forever, which is exactly the
     * permanent divergence the class doc promises cannot happen.
     *
     * <p>For every mark at or past {@link #PENDING_RECONCILE_TIMEOUT_MILLIS} the mark is dropped. If
     * {@link #applySet} deferred a snapshot while the freeze stood, and the mirror is still
     * registered, that snapshot is applied now with the {@code sampleTimeSeconds} it arrived with.
     * Re-using the original (old) sample time is deliberate: {@link CoopFleetMirror#applySnapshot}
     * runs its {@code isStaleSample} check against the newest motion sample and skips only the
     * position stamp when the sample is older, while transponder state, sensors, roster and action
     * text still apply. Stamping a stale position into the interpolation buffer would yank the mirror
     * backwards; skipping the roster would leave the divergence in place.
     *
     * @param nowMillis the pump's wall clock for this frame
     */
    public void expirePendingReconcile(long nowMillis) {
        if (pendingReconcile.isEmpty()) {
            return;
        }
        List<String> expired = new ArrayList<>();
        for (Map.Entry<String, PendingReconcile> entry : pendingReconcile.entrySet()) {
            if (nowMillis - entry.getValue().markedAtMillis() >= PENDING_RECONCILE_TIMEOUT_MILLIS) {
                expired.add(entry.getKey());
            }
        }
        for (String id : expired) {
            PendingReconcile pending = pendingReconcile.remove(id);
            CoopNpcFleetSnapshot deferred = pending == null ? null : pending.deferredSnapshot();
            CoopNpcMirror mirror = mirrors.get(id);
            if (deferred != null && mirror != null) {
                mirror.applySnapshot(deferred, pending.deferredSampleTimeSeconds());
                lastAppliedHash.put(id, deferred.fleetHash());
                lastAppliedHulls.put(id, hullsOf(deferred));
                CoopLog.info(CoopFleetMirrorRegistry.class, "Coop mirror post-battle freeze timed"
                        + " out, applying the host's last snapshot coopFleetId=" + id
                        + " fleetHash=" + deferred.fleetHash());
            } else {
                CoopLog.info(CoopFleetMirrorRegistry.class, "Coop mirror post-battle freeze timed"
                        + " out with no deferred snapshot; the next set applies normally"
                        + " coopFleetId=" + id);
            }
        }
    }

    /** Fleets currently frozen pending the host's battle reconciliation (diagnostics + tests). */
    public Set<String> pendingReconcileIds() {
        return new java.util.LinkedHashSet<>(pendingReconcile.keySet());
    }

    /** Routes motion records to existing mirrors; records for unknown fleets are ignored (the next
     * set creates them). {@code sampleTimeSeconds} is the datagram section's stream-time stamp. */
    public void applyMotion(List<CoopNpcFleetMotion> motions, double sampleTimeSeconds) {
        if (motions == null || motions.isEmpty()) {
            return;
        }
        for (CoopNpcFleetMotion motion : motions) {
            CoopNpcMirror mirror = mirrors.get(motion.coopFleetId());
            if (mirror != null) {
                // Deliberately not gated on the post-battle freeze: motion carries no roster, and a
                // surviving mirror must keep moving while its roster waits for the host.
                mirror.applyMotion(motion, sampleTimeSeconds);
            }
        }
    }

    /**
     * Phase 29 M1, once per frame from the pump: every mirror renders its buffered trajectory at the
     * shared cursor. Runs (harmlessly) while paused — the cursor simply has not moved.
     */
    public void advanceMotion(double cursorSeconds) {
        if (Double.isNaN(cursorSeconds)) {
            return;
        }
        for (CoopNpcMirror mirror : mirrors.values()) {
            mirror.advanceMotion(cursorSeconds);
        }
    }

    /**
     * Re-asserts every mirror's engagement shield. Driven once per frame by the pump: the shield is a
     * ~1 s fader that nothing else refreshes, so skipping a frame would leave the mirrors engageable.
     *
     * <p>The one exception is the mirror the local player has targeted for interaction, whose shield
     * is cleared instead so the engine's player-combat-initiation block will actually open the
     * encounter. The decision is threaded in from the pump — the mirrors never read the sector.
     *
     * <p>Phase 14b folds the per-frame sensor re-assert into the same pass, for the same reason and at
     * the same cost profile: {@link CoopNpcMirror#assertSensorState()}.
     *
     * @param playerInteractionTarget the local player fleet's interaction target, or null for none
     */
    public void assertEngagementShields(Object playerInteractionTarget) {
        assertEngagementShields(playerInteractionTarget, clockMillis.getAsLong());
    }

    /**
     * Clock-injected form; the pump drives this one so the whole frame shares one clock read, and
     * tests drive it to pin the mirrors' re-assert cadence.
     *
     * @param nowMillis the pump's wall clock (see {@link CoopNpcMirror#assertEngagementShield})
     */
    public void assertEngagementShields(Object playerInteractionTarget, long nowMillis) {
        for (CoopNpcMirror mirror : mirrors.values()) {
            mirror.assertEngagementShield(playerInteractionTarget, nowMillis);
            mirror.assertSensorState();
        }
    }

    /** Disposes every mirror and clears the registry (session end / teardown). */
    public void disposeAll() {
        for (CoopNpcMirror mirror : mirrors.values()) {
            mirror.dispose();
        }
        mirrors.clear();
        pendingReconcile.clear();
        lastAppliedHash.clear();
        lastAppliedHulls.clear();
        mirrorLocationId.clear();
        dialogMirrorId = null;
        dialogHoldStartedAtMillis = 0L;
        dialogDeferredSnapshot = null;
        dialogDeferredSampleTimeSeconds = 0.0;
        dialogHeldLoggedHash = null;
    }

    public int size() {
        return mirrors.size();
    }

    /** The currently mirrored host fleet ids (used by the CoopDebug NPC-set dump). */
    public Set<String> fleetIds() {
        return new java.util.LinkedHashSet<>(mirrors.keySet());
    }

    /**
     * Cheap change detector for the mirrored id set: a rolling hash over the ids in registry order.
     * The CoopDebug NPC-set dump ran {@link #fleetIds()} (a fresh 43-entry LinkedHashSet) plus a string
     * concat every frame just to find out nothing had changed, which perturbed the very measurement
     * runs it was on for (perf audit #16). Order-sensitive on purpose — insertion order changing is
     * itself a change worth printing — and free, because {@code String.hashCode} is cached.
     */
    public int fleetIdsHash() {
        int hash = 1;
        for (String id : mirrors.keySet()) {
            hash = 31 * hash + (id == null ? 0 : id.hashCode());
        }
        return hash;
    }

    /**
     * A standing freeze. {@code deferredSnapshot} is the most recent snapshot {@link #applySet}
     * skipped for this fleet (null until one arrives), kept so {@link #expirePendingReconcile} can
     * apply the host's last word rather than waiting for a set that may never come.
     */
    private record PendingReconcile(String markHash, List<String> markHulls, long markedAtMillis,
                                    CoopNpcFleetSnapshot deferredSnapshot,
                                    double deferredSampleTimeSeconds) {
    }
}
