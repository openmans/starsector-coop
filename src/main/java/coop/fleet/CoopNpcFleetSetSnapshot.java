package coop.fleet;

import coop.handshake.CoopChecksum;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * The host's full authoritative set of non-player campaign fleets, carried by the reliable TCP
 * {@code NPC_FLEET_SET} message (Phase 9). The whole set is rebroadcast whenever the structural state
 * of the fleets <em>near a player</em> changes ({@link #computeNearHash}, since 2026-09-14), and —
 * since 2026-09-05 — also when the rate-limited {@link #computeSoftHash} changes, at most once every
 * {@code CoopNpcFleetReplicator.SOFT_RESYNC_INTERVAL_MILLIS}; the guest reconciles
 * against it idempotently (add fleets present here but missing locally, dispose mirrors absent here).
 * Full-set rebroadcast is chosen for v1 because it is self-correcting (no add/remove delta ordering or
 * lost-packet bugs). There are exactly two send triggers and nothing here may add a third.
 *
 * <p>{@link #setHash()} is order-independent and folds in each fleet's identity, name, faction,
 * location, transponder state and roster ({@code fleetHash}), so it flips on spawn/despawn, rename,
 * faction change, system jump, transponder toggle or roster edit — the changes the guest has to
 * re-apply promptly rather than merely interpolate.
 *
 * <p><b>Revised 2026-09-13: cosmetic action text left the structural hash.</b> The tooltip line
 * ({@code aiAssignmentSummary}) used to be folded in here, and it dominated the wire. Measured live
 * on 2026-09-13: 291 structural sends against 8 health sends, with the full 33-fleet set going out
 * once per second for minutes while the guest sat in a busy trade system — because somewhere in that
 * system a fleet's line flipped from "returning to X" to "delivering Y to Z" on nearly every tick, and
 * one fleet's cosmetic text was enough to re-send all 33. On loopback that is invisible; on a WAN link
 * it is precisely the payload the Phase 20 diet was about. Action text now rides
 * {@link #computeSoftHash}, which shares the health trigger's 10 s floor, so a text-only change costs
 * at most one set per 10 s and no structural change is delayed by even a frame.
 *
 * <p><b>Revised 2026-09-14 (finding S4-C remainder): structural is now scoped to the observers'
 * locations.</b> The 2026-09-13 split stopped the text storm but left a second one. The replicated
 * population is sector-wide on purpose ({@code forEachReplicatedFleet} walks every location), so
 * {@link #computeSetHash} flips on a spawn, despawn, jump or transponder toggle <em>anywhere</em> —
 * and NPC fleets do all four constantly in systems neither player has ever visited. Measured live
 * with both players stationary (33 bridge samples over 28 s): 12 structural sends, every one of them
 * caused by a fleet in Corvus / Arcadia / Eos Exodus / Valhalla / hyperspace despawning (roster
 * emptied, then gone), spawning, changing locationId or toggling its transponder — bursts of 19-29
 * full sets a minute, ~20-25 KB each for 38 fleets, none of it observable by either player. The rule
 * now: fold a fleet's structural fields into {@link #computeNearHash} when its {@code locationId} is
 * one of the observers' (host player fleet, guest mirror; hyperspace counts as a location like any
 * other), and into the rate-limited {@link #computeSoftHash} otherwise. A far fleet's structural
 * change still reaches the guest, just on the 10 s floor instead of within the frame — which is the
 * delay the guest already tolerates for it, since it cannot see that system until it travels there,
 * and travelling there makes those fleets near. Each send still carries the FULL set: the payload is
 * unchanged and the guest's add/dispose reconciliation still depends on seeing every fleet.
 *
 * <p><b>Name stays structural (decided 2026-09-13).</b> A fleet is named when it spawns and normally
 * keeps that name for life; renames are rare events (inflation-time relabels, the {@code "Your
 * &lt;name&gt;"} / partner labels) rather than per-tick status churn, so they were not part of the
 * measured storm. Name is identity, it has no carrier other than this set (the guest's
 * {@code refreshIdentity} only sees a rename when a set arrives), and holding it behind a 10 s floor
 * would save nothing measurable while leaving a visibly stale label on the guest.
 *
 * <p>Transponder state is in the hash because it is the only place it travels: the 10 Hz
 * {@code NPC_FLEET_MOTION} datagram does not carry it, and on the guest a mirror's transponder flag is
 * the difference between full faction identification across the entire detection range and
 * identification only inside 10% of it ({@code BaseCampaignEntity.getVisibilityLevelTo}, engine line
 * 1206/1217). Without it a mirror kept whatever transponder state it had at the last structural change
 * and rendered at the wrong tier indefinitely.
 *
 * <p><b>Revised R13: the frame is scoped, and the scope rides a trailing optional group.</b>
 * The payload used to be sector-wide on every send. It is now the fleets of the <em>cells</em> the two
 * players are in — a cell being a whole star system (any distance inside it is shared) or a
 * 3000&nbsp;su radius in hyperspace — carried as {@link #scope()}, a group line
 * ({@code #scope|locationId|...}) appended <b>after</b> the last fleet line. Two consequences:
 * <ul>
 *   <li><b>Reconcile is scoped.</b> A scoped frame is authoritative only for the locations it names,
 *       so {@link CoopFleetMirrorRegistry} disposes a mirror the frame omits only when that mirror
 *       sits in one of those locations; mirrors of other cells are left alone, frozen at their last
 *       replicated state until a frame for their own cell arrives. Without this, cutting the payload
 *       down to two systems would have deleted every other system's mirrors on arrival.</li>
 *   <li><b>Safe for a pre-R13 peer.</b> The header stays {@code count|setHash}
 *       ({@link CoopFleetCodec#SET_HEADER_FIELD_COUNT}) and the group is past the declared fleet
 *       count, so an old decoder reads the frame as one without a scope — i.e. as the whole world,
 *       exactly its own behaviour — instead of throwing. A frame from before R13 has no group at all
 *       and decodes to a null scope, which the receiver also treats as the whole world.</li>
 * </ul>
 *
 * <p>Encoding packs each (multi-line) per-fleet encoding onto a single line via
 * {@link CoopFleetCodec#escape}, joined by newlines, so the flat envelope can carry the whole set as
 * one body string.
 *
 * <p><b>This wave: the same frame may also be an increment.</b> A host that has already sent a cell
 * and is sending again for a change it can describe as "these ids arrived or moved, these ids left"
 * puts only those fleet bodies on the wire and names the departures in a second trailing group,
 * {@code #delta|baseHash|removedId...} ({@link #delta()}). The header stays {@code count|setHash} with
 * {@code count} counting the lines that follow, so the frame is a valid one for every decoder that
 * was written before the group existed — it reads a shorter set, which is why the group is the only
 * thing that may ever make a frame incremental, and why the sender only emits one to a peer that
 * completed this build's handshake ({@code CoopNpcCellDelta}). A frame with no group is a whole cell
 * set, byte for byte what it always was.
 */
public record CoopNpcFleetSetSnapshot(List<CoopNpcFleetSnapshot> fleets, String setHash,
                                     Set<String> scope, Delta delta) {

    /**
     * The optional increment a frame may carry (this wave): the content hash of the set it was
     * diffed against, and the ids it drops. A frame with a non-null {@code delta} is
     * <b>incremental</b> — {@link #fleets()} holds only the ids that were added or whose content
     * moved, and every other fleet of the frame's cells is unchanged, so the receiver neither
     * re-applies it nor disposes it. A null delta is the whole-cell set every earlier wave sent.
     *
     * @param baseHash the {@code CoopNpcCellSnapshot} content address of the set this increment was
     *                 taken against; provenance for a divergence check, empty when the sender has none
     * @param removed  ids the receiver must dispose, canonical: sorted, de-duplicated, no blanks
     */
    public record Delta(String baseHash, List<String> removed) {

        public Delta {
            baseHash = baseHash == null ? "" : baseHash;
            removed = canonicalIds(removed);
        }
    }

    public CoopNpcFleetSetSnapshot {
        fleets = fleets == null ? List.of() : List.copyOf(fleets);
        setHash = setHash == null ? "" : setHash;
        scope = canonicalScope(scope);
    }

    /**
     * The pre-R13 shape: a set with no scope, which every receiver treats as authoritative for the
     * whole world. Kept because every sender that has no better answer (a test fixture, a recorded
     * body, a host that cannot read either player's location) must still be able to say "this is
     * everything", and because that is exactly what the field's absence means.
     */
    public CoopNpcFleetSetSnapshot(List<CoopNpcFleetSnapshot> fleets, String setHash) {
        this(fleets, setHash, null, null);
    }

    /** The R13 shape: a scoped whole-cell set, no increment. */
    public CoopNpcFleetSetSnapshot(List<CoopNpcFleetSnapshot> fleets, String setHash, Set<String> scope) {
        this(fleets, setHash, scope, null);
    }

    /** Whether this frame is an increment rather than a whole cell set. */
    public boolean hasDelta() {
        return delta != null;
    }

    /**
     * Sorted and de-duplicated for the same reason a scope is: the group is compared and
     * round-tripped, and a fleet set is a set. A null input is the empty list.
     */
    private static List<String> canonicalIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<String> sorted = new ArrayList<>(ids);
        sorted.removeIf(id -> id == null || id.isEmpty());
        if (sorted.isEmpty()) {
            return List.of();
        }
        sorted.sort(null);
        // A duplicate id names the same fleet twice; set semantics keep one.
        List<String> unique = new ArrayList<>(sorted.size());
        String previous = null;
        for (String id : sorted) {
            if (!id.equals(previous)) {
                unique.add(id);
                previous = id;
            }
        }
        return List.copyOf(unique);
    }

    /**
     * Sorted and de-duplicated so two frames naming the same locations encode to identical bytes
     * (the group is compared, logged and round-tripped) no matter what order the caller's set holds.
     * An empty set means "no scope", never "a scope of nothing": a frame that is authoritative for no
     * location at all would freeze the guest's entire mirror population, which is the one reading
     * nothing on the sending side ever intends.
     */
    private static Set<String> canonicalScope(Set<String> scope) {
        if (scope == null || scope.isEmpty()) {
            return null;
        }
        List<String> ids = new ArrayList<>(scope);
        ids.removeIf(id -> id == null || id.isEmpty());
        if (ids.isEmpty()) {
            return null;
        }
        ids.sort(null);
        return java.util.Collections.unmodifiableSet(new java.util.LinkedHashSet<>(ids));
    }

    /** Whether this frame names the locations it is authoritative for (R13). */
    public boolean hasScope() {
        return scope != null && !scope.isEmpty();
    }

    /** Builds a set with no scope (whole world), computing the order-independent {@link #setHash()}. */
    public static CoopNpcFleetSetSnapshot create(List<CoopNpcFleetSnapshot> fleets) {
        return create(fleets, null);
    }

    /** Builds a scoped set, computing the order-independent {@link #setHash()}. */
    public static CoopNpcFleetSetSnapshot create(List<CoopNpcFleetSnapshot> fleets, Set<String> scope) {
        List<CoopNpcFleetSnapshot> safe = fleets == null ? List.of() : fleets;
        return new CoopNpcFleetSetSnapshot(safe, computeSetHash(safe), scope);
    }

    /**
     * Order-independent hash over each fleet's identity/name/faction/location/transponder/roster —
     * the fields whose change the guest must act on within the tick, not within ten seconds. Name is
     * in the hash for the same reason transponder state is: the 1 Hz set is its only carrier, and
     * {@code sendSetIfChanged} only rebroadcasts when this hash moves, so a rename (the 2026-08-19
     * identity fix) that did not flip it would sit on the host until an unrelated structural change
     * happened to flush it. Location is here because a change of it moves the mirror between systems.
     *
     * <p><b>Action text is deliberately absent since 2026-09-13</b> — see the class doc for the
     * measurement. It is cosmetic tooltip prose that re-words itself several times a minute per fleet
     * in a busy system, and while it was folded in here one fleet's re-wording re-sent the whole set.
     * It moved to the rate-limited {@link #computeSoftHash} trigger, which puts the very same message
     * on the wire at most once per {@code CoopNpcFleetReplicator.SOFT_RESYNC_INTERVAL_MILLIS}.
     *
     * <p><b>Health is deliberately absent</b> — CR and hull fraction are not in {@code fleetHash}
     * (see {@link CoopFleetSnapshot#computeFleetHash}) and so are not in this hash either, because a
     * flip here means the guest re-applies structure and the guest's freeze-release logic
     * ({@code CoopFleetMirrorRegistry}) reads {@code fleetHash} as "the ship set changed". Health
     * reaches the guest through the same rate-limited {@link #computeSoftHash} trigger in
     * {@code CoopNpcFleetReplicator}, which sends the very same set message without disturbing the
     * meaning of either hash.
     *
     * <p><b>Since 2026-09-14 this is no longer the send trigger</b> — {@link #computeNearHash} is,
     * and this whole-sector hash remains as the set's own identity field ({@link #setHash()}, carried
     * on the wire and reported by the pump's diagnostics). Read the class doc before wiring it back
     * into a send decision: sector-wide structural churn in systems no player is in was the second
     * storm (2026-09-14), and this hash is exactly what flipped for it.
     */
    public static String computeSetHash(List<CoopNpcFleetSnapshot> fleets) {
        List<String> records = new ArrayList<>();
        if (fleets != null) {
            for (CoopNpcFleetSnapshot fleet : fleets) {
                records.add(structuralRecord(fleet));
            }
        }
        records.sort(null);
        return CoopChecksum.sha256Text(String.join("\n", records));
    }

    /**
     * The first send trigger since 2026-09-14: {@link #computeSetHash} restricted to the fleets in a
     * location an observer is in. Same per-fleet record, so every field that used to make a send
     * immediate still does — for the fleets a player can actually see. Because a fleet's record is
     * simply absent when it is far, near-set <em>membership</em> moves this hash too: a fleet jumping
     * into an observer's system, or out of it, flips it in the frame it happens, which is what the
     * guest's add/dispose reconciliation and {@code CoopFleetMirrorRegistry}'s freeze release need.
     *
     * <p>Everything not folded in here is folded into {@link #computeSoftHash(List, Set)} instead —
     * delayed, never dropped. See the class doc for the 2026-09-14 measurement.
     *
     * <p><b>An empty observer set means "everything is near", not "nothing is".</b> The replicator
     * derives the set from live engine reads, and the one way it comes back empty is that neither
     * the host fleet nor the guest mirror could answer where it is. Treating that as "nothing is
     * observable" would hold every structural change behind the 10 s floor for as long as the engine
     * stayed unreadable; treating it as "everything is observable" degrades to exactly the
     * pre-2026-09-14 behaviour, which is bounded extra traffic rather than a stale guest.
     */
    public static String computeNearHash(List<CoopNpcFleetSnapshot> fleets,
                                         Set<String> observerLocationIds) {
        return computeNearHash(fleets, observerLocationIds, null);
    }

    /**
     * S4-C refinement: excludes ephemeral empty-roster fleets that were never mirrored to the
     * guest ({@code previouslySentIds} is non-null and does not contain the fleet id) so a fleet
     * despawning before the guest ever saw it cannot trigger an immediate full-set resend.
     */
    public static String computeNearHash(List<CoopNpcFleetSnapshot> fleets,
                                         Set<String> observerLocationIds,
                                         Set<String> previouslySentIds) {
        List<String> records = new ArrayList<>();
        if (fleets != null) {
            for (CoopNpcFleetSnapshot fleet : fleets) {
                if (!isNear(fleet, observerLocationIds)) {
                    continue;
                }
                if (previouslySentIds != null && fleet.members().isEmpty()
                        && !previouslySentIds.contains(fleet.coopFleetId())) {
                    continue;
                }
                records.add(structuralRecord(fleet));
            }
        }
        records.sort(null);
        return CoopChecksum.sha256Text(String.join("\n", records));
    }

    /** The per-fleet structural line {@link #computeSetHash} and {@link #computeNearHash} both fold. */
    private static String structuralRecord(CoopNpcFleetSnapshot fleet) {
        return fleet.coopFleetId() + "|" + fleet.factionId() + "|"
                + fleet.locationId() + "|" + (fleet.transponderOn() ? "1" : "0")
                + "|" + fleet.fleetHash() + "|" + fleet.name();
    }

    /**
     * One fleet's <b>content</b> as the delta path compares it: the structural record (what
     * {@link #computeSetHash} and {@link #computeNearHash} fold), the member CR/hull in the same 5%
     * buckets {@link #computeHealthHash} folds, and the cosmetic action text {@link #computeSoftHash}
     * folds. It is deliberately the union of both send triggers and of nothing else: a field outside
     * them can change without any frame being due, so a body re-sent for it would be traffic nobody
     * asked for; a field inside them that this projection missed would be a change the delta silently
     * dropped — which is the only way the incremental path can be wrong.
     *
     * <p>Motion is left out on purpose. Position and velocity are on the wire in every set body, they
     * move on every frame for a flying fleet, and the 10 Hz motion stream is their carrier; folding
     * them in would make every fleet "changed" on every tick and no delta would ever be smaller.
     */
    static String contentRecord(CoopNpcFleetSnapshot fleet) {
        List<String> members = new ArrayList<>();
        for (CoopFleetSnapshot.Member member : fleet.members()) {
            members.add(member.fleetMemberId() + ":" + healthBucket(member.cr())
                    + "/" + healthBucket(member.hullFraction()));
        }
        members.sort(null);
        return structuralRecord(fleet) + "|" + String.join(",", members)
                + "|" + fleet.aiAssignmentSummary();
    }

    /**
     * Whether a fleet sits in a location an observer is in. Null/empty observer set = every fleet is
     * near; see {@link #computeNearHash} for why that is the safe direction to fail in.
     */
    private static boolean isNear(CoopNpcFleetSnapshot fleet, Set<String> observerLocationIds) {
        return observerLocationIds == null || observerLocationIds.isEmpty()
                || observerLocationIds.contains(fleet.locationId());
    }

    /**
     * The second and last send trigger for {@code NPC_FLEET_SET} (2026-09-13): everything the guest
     * needs eventually but not promptly, folded into one hash so there is still exactly one
     * rate-limited trigger behind {@code CoopNpcFleetReplicator.SOFT_RESYNC_INTERVAL_MILLIS}. Two
     * things live here — member CR/hull in 5% buckets ({@link #computeHealthHash}) and each fleet's
     * cosmetic action text — and they share the floor because they share the reason: neither is worth
     * a full set at 1 Hz, and both are carried by nothing else on the wire.
     *
     * <p>A flip here decides only <em>whether to send</em>. The arriving set is structurally identical
     * to the last one as far as the guest is concerned, and the receive path paints health onto the
     * existing members ({@code CoopFleetMirror#updateMemberState}) and re-pins the action text
     * ({@code CoopFleetMirror#applyActionText}, which runs on every snapshot, not only on hash change)
     * without rebuilding a roster.
     *
     * <p>Since 2026-09-14 the replicator compares {@link #computeSoftHash(List, Set)}, which is this
     * hash plus the structural fields of the fleets no observer is near; this form is the health/text
     * half on its own.
     */
    public static String computeSoftHash(List<CoopNpcFleetSnapshot> fleets) {
        List<String> records = new ArrayList<>();
        if (fleets != null) {
            for (CoopNpcFleetSnapshot fleet : fleets) {
                records.add(fleet.coopFleetId() + "|" + fleet.aiAssignmentSummary());
            }
        }
        records.sort(null);
        return CoopChecksum.sha256Text(
                computeHealthHash(fleets) + "\n" + String.join("\n", records));
    }

    /**
     * The rate-limited trigger the replicator actually compares since 2026-09-14: the soft hash above
     * (health + action text, sector-wide) plus the <em>structural</em> fields of every fleet
     * {@link #computeNearHash} left out because no observer is in its location.
     *
     * <p>An overload rather than a separate {@code computeFarHash} the replicator would have to
     * combine: there is still exactly one rate-limited trigger, one field to remember and one
     * comparison to make in {@code sendSetIfChanged}, and the "at most one set per
     * {@code SOFT_RESYNC_INTERVAL_MILLIS}" guarantee stays a property of a single hash instead of
     * something the caller has to reassemble correctly. The one-argument form is kept for the
     * hash-semantics tests and for anyone reasoning about health/text alone.
     *
     * <p>A far fleet despawning, spawning, jumping or toggling its transponder therefore costs one
     * full set per 10 s no matter how many of them do it, and the guest still gets the complete
     * picture on that set — the payload never shrank.
     *
     * <p><b>R13:</b> the replicator now passes only the fleets of the frame's scope, and a fleet in a
     * system no observer is in is not among them, so {@code farRecords} comes back empty there and
     * this form is exactly the health/action-text hash over what is on the wire. The overload is kept
     * for the unscoped fallback (an unreadable observer set, where every fleet is near by the rule
     * above) and for the hash-semantics tests.
     */
    public static String computeSoftHash(List<CoopNpcFleetSnapshot> fleets,
                                         Set<String> observerLocationIds) {
        List<String> farRecords = new ArrayList<>();
        if (fleets != null) {
            for (CoopNpcFleetSnapshot fleet : fleets) {
                if (!isNear(fleet, observerLocationIds)) {
                    farRecords.add(structuralRecord(fleet));
                }
            }
        }
        farRecords.sort(null);
        return CoopChecksum.sha256Text(
                computeSoftHash(fleets) + "\n" + String.join("\n", farRecords));
    }

    /**
     * Order-independent hash over every member's CR and hull fraction, bucketed to 5%. The health
     * half of the rate-limited {@link #computeSoftHash} trigger (it was that trigger outright until
     * 2026-09-13, when action text joined it): {@link #computeSetHash} is structural on purpose, and
     * the 10 Hz {@code NPC_FLEET_MOTION} datagram carries neither CR nor hull, so before this existed
     * a fleet that repaired from 30% hull to full produced no wire traffic at all and the guest's
     * mirror showed the damage until some unrelated field of some fleet happened to move.
     *
     * <p>The 5% buckets and the replicator's 10 s floor are what keep this from re-creating the
     * 2026-08-17 rebuild storm the structural hash was carved out to stop: this hash only decides
     * <em>whether to send</em>, and the guest's receive path treats the arriving set as unchanged
     * structure and paints CR/hull onto the existing members in place
     * ({@code CoopFleetMirror#updateMemberState}). A percent-accurate hash would fire every second on
     * any repairing fleet; a 5% step on a fleet under repair fires a few times per recovery.
     */
    public static String computeHealthHash(List<CoopNpcFleetSnapshot> fleets) {
        List<String> records = new ArrayList<>();
        if (fleets != null) {
            for (CoopNpcFleetSnapshot fleet : fleets) {
                List<String> members = new ArrayList<>();
                for (CoopFleetSnapshot.Member member : fleet.members()) {
                    members.add(member.fleetMemberId() + ":" + healthBucket(member.cr())
                            + "/" + healthBucket(member.hullFraction()));
                }
                members.sort(null);
                records.add(fleet.coopFleetId() + "|" + String.join(",", members));
            }
        }
        records.sort(null);
        return CoopChecksum.sha256Text(String.join("\n", records));
    }

    /** A 0..1 fraction onto 5% steps; a NaN reading buckets as 0 rather than poisoning the hash. */
    private static int healthBucket(float value) {
        return Float.isNaN(value) ? 0 : Math.round(value * 20f);
    }

    public String encode() {
        StringBuilder out = new StringBuilder(64 + fleets.size() * 96);
        out.append(Integer.toString(fleets.size())).append('|').append(CoopFleetCodec.escape(setHash));
        for (CoopNpcFleetSnapshot fleet : fleets) {
            out.append('\n').append(CoopFleetCodec.escape(fleet.encode()));
        }
        appendScopeGroup(out);
        appendDeltaGroup(out);
        return out.toString();
    }

    /**
     * Appends the R13 scope group <em>past</em> the declared fleet count, which is the whole
     * compatibility trick: a pre-R13 decoder stops at {@code count} fleet lines and never looks here,
     * so it reads a scoped frame as the unscoped (whole-world) set it knows. {@link #canonicalScope}
     * already sorted the ids, so the same scope always produces the same bytes.
     */
    private void appendScopeGroup(StringBuilder out) {
        if (!hasScope()) {
            return;
        }
        out.append('\n').append(CoopFleetCodec.SET_SCOPE_GROUP_TAG);
        for (String locationId : scope) {
            out.append('|').append(CoopFleetCodec.escape(locationId));
        }
    }

    /**
     * Appends the delta group after the scope, again past the declared fleet count. Its presence is
     * the whole of the "this frame is an increment" signal; its absence is a whole cell set, which is
     * what every earlier sender produced and what every fallback still produces. The removed ids are
     * canonical (sorted, de-duplicated) so the same increment always encodes to the same bytes.
     */
    private void appendDeltaGroup(StringBuilder out) {
        if (delta == null) {
            return;
        }
        out.append('\n').append(CoopFleetCodec.SET_DELTA_GROUP_TAG)
                .append('|').append(CoopFleetCodec.escape(delta.baseHash()));
        for (String removedId : delta.removed()) {
            out.append('|').append(CoopFleetCodec.escape(removedId));
        }
    }

    public static CoopNpcFleetSetSnapshot decode(String encoded) {
        Objects.requireNonNull(encoded, "encoded");
        String[] lines = encoded.split("\n", -1);
        if (lines.length == 0) {
            throw new IllegalArgumentException("Empty NPC fleet set");
        }
        List<String> header = CoopFleetCodec.split(lines[0]);
        if (header.size() != CoopFleetCodec.SET_HEADER_FIELD_COUNT) {
            throw new IllegalArgumentException("Expected " + CoopFleetCodec.SET_HEADER_FIELD_COUNT
                    + " set header fields, got " + header.size());
        }
        int count = Integer.parseInt(header.get(0));
        if (count < 0) {
            throw new IllegalArgumentException("Negative fleet count: " + count);
        }
        if (lines.length - 1 < count) {
            throw new IllegalArgumentException("Declared " + count + " fleets but only "
                    + (lines.length - 1) + " fleet lines present");
        }
        List<CoopNpcFleetSnapshot> fleets = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            fleets.add(CoopNpcFleetSnapshot.decode(CoopFleetCodec.unescape(lines[i + 1])));
        }
        Trailing trailing = decodeTrailingGroups(lines, count);
        return new CoopNpcFleetSetSnapshot(fleets, header.get(1), trailing.scope(), trailing.delta());
    }

    /** The optional groups that follow the fleet lines: R13's scope, then this wave's increment. */
    private record Trailing(Set<String> scope, Delta delta) {
    }

    /**
     * Reads the optional groups that follow the fleet lines (R13: the scope, then the increment).
     *
     * <p>Tolerant in both directions on purpose. An <b>absent</b> group means a pre-R13 sender (for
     * the scope) or a whole-cell frame (for the delta), and the frame is then authoritative for the
     * whole world / for all of its cells — the sender's own behaviour, and the only reading under
     * which an old body cannot delete live mirrors. An <b>unrecognised</b> group is skipped rather
     * than rejected: this is the one place a later phase can append another trailing group without
     * every peer having to be upgraded in lockstep. A repeated group, or a repeated id inside one, is
     * idempotent (set semantics), so a re-sent or duplicated group changes nothing.
     */
    private static Trailing decodeTrailingGroups(String[] lines, int count) {
        Set<String> scope = null;
        Delta delta = null;
        // Start past the declared fleet count: a pre-R13 frame (SET_TRAILING_GROUPS_PRE_SCOPE == 0)
        // has nothing here, and the loop body simply never runs for it.
        for (int i = count + 1; i < lines.length; i++) {
            String line = lines[i];
            if (line == null || line.isEmpty()) {
                continue;
            }
            List<String> group = CoopFleetCodec.split(line);
            if (group.isEmpty()) {
                continue;
            }
            if (CoopFleetCodec.SET_SCOPE_GROUP_TAG.equals(group.get(0))) {
                if (scope == null) {
                    scope = new java.util.LinkedHashSet<>(4);
                }
                for (int field = 1; field < group.size(); field++) {
                    String locationId = group.get(field);
                    if (locationId != null && !locationId.isEmpty()) {
                        scope.add(locationId);
                    }
                }
                continue;
            }
            if (CoopFleetCodec.SET_DELTA_GROUP_TAG.equals(group.get(0))) {
                // First field after the tag is the base hash and may legitimately be empty, so it is
                // read by position rather than skipped when blank.
                String baseHash = group.size() > 1 ? group.get(1) : "";
                List<String> removed = new ArrayList<>(Math.max(0, group.size() - 2));
                for (int field = 2; field < group.size(); field++) {
                    removed.add(group.get(field));
                }
                // A repeated delta group merges into the one already read: the tag says "increment",
                // and dropping either half would leave the receiver's set wrong.
                if (delta != null) {
                    List<String> merged = new ArrayList<>(delta.removed());
                    merged.addAll(removed);
                    delta = new Delta(delta.baseHash(), merged);
                } else {
                    delta = new Delta(baseHash, removed);
                }
            }
        }
        return new Trailing(scope, delta);
    }
}
