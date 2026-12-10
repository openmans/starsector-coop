package coop.fleet;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import org.lwjgl.util.vector.Vector2f;
import coop.net.CoopMessages;
import coop.net.CoopNetService;
import coop.session.CoopSessionState;
import coop.util.CoopDebug;
import coop.util.CoopFrameProfiler;
import coop.util.CoopLog;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Host-side Phase 9 replicator: makes the entire non-player campaign fleet population
 * host-authoritative. Each tick it enumerates every real NPC fleet (skipping the local player fleet,
 * the Phase 8 guest-player mirror, and stations) and:
 *
 * <ul>
 *   <li>emits the scoped {@code NPC_FLEET_SET} over reliable TCP whenever the structural state of the
 *       fleets in a location an observer is in changes ({@link CoopNpcFleetSetSnapshot#computeNearHash},
 *       2026-09-14), and at most once every {@link #SOFT_RESYNC_INTERVAL_MILLIS} when only soft state
 *       moved — member CR/hull or cosmetic action text
 *       ({@link CoopNpcFleetSetSnapshot#computeSoftHash(java.util.List, java.util.Set)}) within the same
 *       scope;</li>
 *   <li>emits {@code NPC_FLEET_MOTION} over UDP at 10 Hz for fleets in a location where either player
 *       currently is, within {@link #streamRadius} of one of them (bounded bandwidth; off-screen
 *       mirrors keep their last set position).</li>
 * </ul>
 *
 * <h2>R13: the set is scoped to the players' cells</h2>
 * A <em>cell</em> is one location: a star system as a whole (any distance inside it is shared — that is
 * the R13 rule) or an interest radius in hyperspace ({@link #streamRadius}, the same radius the motion
 * filter uses). {@link #sendSetIfChanged} ships only the fleets of the cells its two observers are in —
 * the host player's location and the guest mirror's location — and names them in the frame's trailing
 * scope group. Before this the message was the whole sector on every send: a spawn, despawn or
 * transponder toggle anywhere re-sent every fleet, and the guest's mirrors in systems nobody was in
 * were re-pinned by traffic that could not be observed.
 *
 * <p>Two things follow, and both are load-bearing:
 * <ul>
 *   <li>traffic for a cell falls to zero once nothing in it changes — a far system's fleets are not
 *       even in the payload, so their motion and churn cannot move either send trigger;</li>
 *   <li>the guest's mirrors outside the scope freeze at their last replicated state rather than being
 *       disposed, because {@code CoopFleetMirrorRegistry} only disposes what the frame's scope covers.
 *       On entering a system the first set creates its mirrors, which is the R13 "supplied by snapshot
 *       on arrival" contract.</li>
 * </ul>
 *
 * <p>If neither player's location can be read the send falls back to the unscoped, whole-sector frame —
 * exactly the pre-R13 behaviour, and the same safe direction {@code computeNearHash} takes: extra
 * traffic beats a guest with a stale world.
 *
 * <h2>This wave: a send may be an increment</h2>
 * A frame that repeats a cell the guest already holds is built by {@link CoopNpcCellDelta} and goes out
 * as the <b>increment</b> — the bodies that arrived or whose content moved, plus the ids that left —
 * whenever that is smaller than the whole cell. {@link #lastCellBase} is what the guest is believed to
 * hold; it is rebuilt after every send from the whole cell (an increment leaves every fleet it did not
 * mention untouched on the other side, so the base is the cell, not the carried slice). The whole set
 * still goes out on the first send, on a cell change, on a forced resend, when the increment would not
 * be smaller, and at least once per {@link CoopNpcCellDelta#FULL_RESYNC_INTERVAL_MILLIS}; each of those
 * logs one {@code Coop NPC cell full cell=… reason=…} line and each increment logs one
 * {@code Coop NPC cell delta cell=… added=… removed=… changed=…} line. The two send <em>triggers</em>
 * above are untouched — this wave only decides the frame's shape once a send is already due.
 *
 * <p>Positions leaving here are run through {@link CoopNpcFleetMotionSmoother} unless the fleet is in
 * the host's own current location. The engine advances every other location once per 60 frames with a
 * 60x timestep, so raw positions from a guest-only system arrive as a once-a-second staircase; the
 * smoother turns that back into continuous motion at the cost of one stride of latency.
 *
 * <p>Stations are skipped: they are deterministic worldgen tied to markets and already exist
 * identically on the guest (the guest suppressor likewise preserves them).
 */
public final class CoopNpcFleetReplicator {
    // Public since Phase 30: the dormant agent bridge (coop.debug) is the second reader of these
    // memory tags — its fleets dump has to report a guest mirror's coopFleetId next to its engine id.
    public static final String PLAYER_MIRROR_TAG = CoopMirrorTags.PLAYER_MIRROR_TAG;
    public static final String NPC_MIRROR_TAG = CoopMirrorTags.NPC_MIRROR_TAG;
    private static final long SET_SYNC_INTERVAL_MILLIS = 1000L;
    private static final long MOTION_INTERVAL_MILLIS = 100L;
    /**
     * Floor between two sends that only the soft hash asked for. CR, hull and the tooltip action line
     * are the replicated fleet state with no carrier of their own — health is out of {@code fleetHash}
     * by design (the 2026-08-17 rebuild storm), action text was pulled out of the structural hash on
     * 2026-09-13, and the 10 Hz motion datagram carries none of it — so without a second trigger a
     * fleet that repairs from 30% hull to full, or re-words its tooltip, ships nothing. Ten seconds is
     * the compromise: all of it is display state, and one extra full set every 10 s is bounded traffic
     * no matter how many fleets in the sector are repairing or re-tasking at once.
     *
     * <p>Since 2026-09-14 this floor also carries the structural state of fleets no player is near
     * (S4-C remainder): the guest cannot observe a far system until it travels there, and travelling
     * there makes those fleets near, so ten seconds of staleness is invisible by construction. The
     * bound argument is unchanged — one extra full set per 10 s however many far systems churn.
     *
     * <p>Since R13 that second half is gone from the wire entirely: a far fleet is not in the scoped
     * payload, so nothing about it can move either trigger and the floor carries only the in-scope
     * cells' health and action text. What it must still do is carry <em>those</em>: with the set now
     * the sole carrier of both, a fleet repairing to full in the system the guest is standing in has
     * to reach it without waiting for an unrelated structural change.
     */
    static final long SOFT_RESYNC_INTERVAL_MILLIS = 10_000L;

    /**
     * Phase 20 M4 motion range filter. A fleet gets 10 Hz motion only while it is within
     * {@code max(RANGE_FLOOR_SU, RANGE_MARGIN * observer.getMaxSensorRangeToDetect(fleet))} of a
     * player position in its own location; everything else rides the {@code NPC_FLEET_SET} alone.
     *
     * <p>Detection is observer-strength times target-profile, so the radius has to be derived from
     * the engine's own answer rather than guessed at with a constant — a fleet running dark and a
     * fleet on sustained burn differ by an order of magnitude. The 1.5x margin covers the swing
     * between two samples of that answer; the 3,000 su floor means a fleet that is about to become
     * detectable has already been streaming for a while, so it does not pop into motion at the exact
     * frame it becomes visible. Without this the hyperspace case is unbounded: one player in
     * hyperspace makes every in-transit fleet in the sector eligible, 100+ fleets with no cap.
     */
    static final float RANGE_FLOOR_SU = 3000f;
    static final float RANGE_MARGIN = 1.5f;
    /**
     * How much further than the streaming radius a fleet already mirrored may drift before the R13
     * scope lets it go (hyperspace only — a system cell is unbounded).
     *
     * <p>Membership in a scoped frame is what creates and disposes mirrors, and a removal or arrival
     * on its own is a structural change: a full set within the frame. Without this band a fleet
     * hovering at exactly the interest radius in hyperspace would add and drop itself (and a set) on
     * every crossing. A fleet the guest already has keeps its mirror until it is twice the radius out,
     * so the churn is bounded to the fleets that genuinely left.
     */
    static final float SCOPE_KEEP_MARGIN = 2f;
    /**
     * How long one {@code getMaxSensorRangeToDetect} answer is reused. The call is an engine stat
     * read per (player, fleet) pair and this path runs at 10 Hz over every fleet in a player's
     * location, so it is cached for a second; a profile can swing inside that second, which is
     * exactly what the 1.5x margin is for.
     */
    private static final long RADIUS_CACHE_MILLIS = 1000L;
    /** Diagnostic cadence for the eligible/filtered counts; {@link CoopDebug}-gated. */
    private static final long RANGE_LOG_INTERVAL_MILLIS = 60_000L;
    /**
     * How many deflated fleets one set tick may inflate for the guest (2026-09-13). {@code
     * inflateIfNeeded} runs the fleet's {@code FleetInflater} — an autofit pass over every ship — so
     * a system the guest has just entered, full of never-visited fleets, could otherwise stall a
     * frame inflating all of them at once. At the set cadence ({@link #SET_SYNC_INTERVAL_MILLIS})
     * this drains a crowded system over a few seconds instead, which is well inside the time it takes
     * the guest to close on any of them.
     */
    static final int MAX_GUEST_INFLATIONS_PER_SET = 4;
    /**
     * Slack the chunk packer holds back for stamps that grow between ticks. A chunk's budget is
     * computed from this tick's epoch and stream time, but the invariant it enforces has to hold on
     * the next tick too, where either number may have gained a decimal digit.
     */
    private static final int STAMP_GROWTH_SLACK_BYTES = 8;

    // CoopFrameProfiler section keys, compile-time constants so the hot path never builds a string.
    // Together these account for the pump's npc.syncReplication total on the host.
    private static final String SECTION_SYSTEM_DRIVER = "npc.systemDriver";
    private static final String SECTION_GUEST_PRESENCE = "npc.guestPresence";
    private static final String SECTION_SEND_SET = "npc.sendSet";
    private static final String SECTION_SEND_MOTION = "npc.sendMotion";

    private final CoopNetService service;
    private final CoopSessionState sessionState;
    private final LongSupplier clockMillis;
    /** Pump-owned (Phase 29 M1): outbound epoch + stream-time stamps for motion datagrams and sets. */
    private final coop.net.CoopStreamClock streamClock;
    /** Phase 20.1 M2: the transport router, not the raw UDP send — see {@link coop.net.CoopStateStreamSink}. */
    private final coop.net.CoopStateStreamSink stateStreamSink;
    /**
     * Phase 20 M4: what each chunk index carried on its last {@link #redundancyDepth} ticks, oldest
     * first. The newest is that chunk's delta baseline; all of them ride along as redundant full
     * sections. Keyed by chunk index rather than by fleet because a chunk's membership is whatever
     * the packer put there — the receiver resolves a delta against the section physically before it
     * in the same datagram, so the two must agree on the same slice.
     */
    private final Map<Integer, ArrayDeque<MotionChunk>> previousChunks = new HashMap<>();
    /**
     * Phase 29 M2: how many previous sends of each chunk ride along as redundancy. 1 normally, 2
     * while the pump's cadence controller is holding the floor tier for a loss reason on a UDP path
     * (see {@link coop.net.CoopDatagramRedundancy}). Depth is part of the chunk-sizing invariant, so
     * changing it drops the held baselines and re-packs from scratch.
     */
    private int redundancyDepth = coop.net.CoopDatagramRedundancy.DEFAULT_DEPTH;
    /** Cached {@code getMaxSensorRangeToDetect} answers, keyed observer-then-target; see the constants. */
    private final Map<RadiusKey, Float> radiusCache = new HashMap<>();
    private long radiusCacheExpiresAtMillis;
    private long nextRangeLogAtMillis;
    private boolean oversizedRecordWarned;
    private final CoopGuestPresence guestPresence = new CoopGuestPresence();
    private final CoopNpcFleetMotionSmoother motionSmoother = new CoopNpcFleetMotionSmoother();

    private long nextSetAtMillis;
    /**
     * Phase 29 line item (landed with 7b): NPC_FLEET_MOTION is a UDP stream stamped with stream time
     * and consumed by the receiver's interpolation buffer, so its cadence is measured in game time.
     * The NPC_FLEET_SET timer above stays on the wall clock — reliable TCP, not interpolated.
     */
    private final coop.net.CoopStreamCadence motionCadence =
            new coop.net.CoopStreamCadence(MOTION_INTERVAL_MILLIS);
    private String lastSetHash = "";
    /**
     * Near hash ({@link CoopNpcFleetSetSnapshot#computeNearHash}) of the last set actually sent — the
     * structural trigger since 2026-09-14. Separate from {@link #lastSetHash}, which stays the
     * whole-sector set identity the pump's diagnostics report.
     */
    private String lastNearHash = "";
    /**
     * Soft hash ({@link CoopNpcFleetSetSnapshot#computeSoftHash(java.util.List, java.util.Set)}) of
     * the last set actually sent: health, action text, and the structural state of the far fleets.
     */
    private String lastSoftHash = "";
    /** Earliest wall-clock time a soft-only change may cause a send; see the interval constant. */
    private long nextSoftResendAtMillis;
    /**
     * The scope {@link #scopeKey} of the last set actually sent (R13), {@code ""} for an unscoped one.
     * A scope change means the frame now speaks for a different set of cells — the guest has to
     * receive it even if every fleet in it hashes the same, or the mirrors of the new cell would never
     * appear and the old cell's would never be let go.
     */
    private String lastSentScope = "";
    private int lastFleetCount;
    /**
     * What the guest's copy of the cell looked like after the last frame that went out (this wave):
     * the cell key, the {@code CoopNpcCellSnapshot} content address of its ids, and one content record
     * per fleet. Null means "nothing was ever sent", which is the first-send fallback; every path that
     * deliberately re-sends everything ({@link #rearmFullBroadcast()}, {@link #forceResendSet()})
     * drops it, because a whole set is the only shape those paths may produce.
     */
    private CoopNpcCellDelta.Base lastCellBase;
    /** When the last whole-set frame went out; the increment's {@code FULL_RESYNC_INTERVAL} floor. */
    private long lastFullSetAtMillis;
    /** S4-C: fleet ids actually sent in the previous {@code NPC_FLEET_SET}; empty before the first send. */
    private Set<String> lastSentFleetIds = Set.of();
    /**
     * Ids that must never ride another {@code NPC_FLEET_SET}: the kills a {@code BATTLE_RESULT} had
     * this host despawn ({@code CoopBattleResultReconciler#isDestroyedByBattle}). The set is the
     * guest's only source of mirrors and is rebuilt from the host's live world every second, so
     * without this a destroyed fleet would be rebroadcast the moment anything else in its cell
     * changed — and the partner would rebuild the hulls it just blew up, at full strength. Injected
     * rather than depended on: this package knows nothing about battles. The default keeps every
     * fleet.
     */
    private Predicate<String> destroyedFleets = id -> false;
    /** Per-fleet {@code fleetHash} last printed by the {@link CoopDebug} roster diagnostic. */
    private final Map<String, String> loggedFleetHashes = new HashMap<>();

    /**
     * @param stateStreamSink where composed motion datagrams go. Mandatory since Phase 20.5: the
     *                        convenience constructor that defaulted it to {@code service::sendDatagram}
     *                        bypassed the pump's escalation router, so a caller who took it got a
     *                        motion stream that ignored the UDP-blocked fallback <em>and</em> the
     *                        over-budget TCP escalation. There is exactly one correct sink and the
     *                        pump owns it, so it is now passed rather than defaulted.
     */
    public CoopNpcFleetReplicator(CoopNetService service, CoopSessionState sessionState,
                                  LongSupplier clockMillis, coop.net.CoopStreamClock streamClock,
                                  coop.net.CoopStateStreamSink stateStreamSink) {
        this.service = Objects.requireNonNull(service, "service");
        this.sessionState = Objects.requireNonNull(sessionState, "sessionState");
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
        this.streamClock = Objects.requireNonNull(streamClock, "streamClock");
        this.stateStreamSink = Objects.requireNonNull(stateStreamSink, "stateStreamSink");
    }

    /**
     * Retunes the motion cadence: 100 ms at the default cadence tier, 200 ms at the floor. The pump
     * owns the decision ({@link coop.net.CoopCadenceController}) and drives both UDP state-stream
     * cadences together, so the receiver's interpolation delay — measured in send intervals — means
     * the same thing for both streams.
     */
    public void setMotionIntervalMillis(long intervalMillis) {
        motionCadence.setIntervalMillis(intervalMillis);
    }

    /**
     * Sets the motion stream's redundancy depth (Phase 29 M2), clamped to
     * [{@link coop.net.CoopDatagramRedundancy#DEFAULT_DEPTH},
     * {@link coop.net.CoopDatagramRedundancy#MAX_DEPTH}].
     *
     * <p>A change discards every held baseline. It has to: each chunk was packed against the sizing
     * invariant of the depth in force when it was packed, and keeping a depth-1-sized batch as one of
     * three sections is exactly the over-budget datagram the invariant exists to prevent. The cost is
     * one tick of full-form, no-redundancy sends while the chunks re-pack — cheaper than the
     * fragmentation it avoids, and depth changes are minutes apart by the controller's hysteresis.
     */
    public void setRedundancyDepth(int depth) {
        int clamped = Math.max(coop.net.CoopDatagramRedundancy.DEFAULT_DEPTH,
                Math.min(coop.net.CoopDatagramRedundancy.MAX_DEPTH, depth));
        if (clamped == redundancyDepth) {
            return;
        }
        redundancyDepth = clamped;
        previousChunks.clear();
    }

    /** The motion stream's redundancy depth currently in force. */
    public int redundancyDepth() {
        return redundancyDepth;
    }

    /** The motion stream's send interval in stream-time milliseconds; diagnostics and tests. */
    public long motionIntervalMillis() {
        return motionCadence.intervalMillis();
    }

    /**
     * Installs the kill tombstone: any id this predicate accepts is left out of every
     * {@code NPC_FLEET_SET} and {@code NPC_FLEET_MOTION} for the life of the session. See
     * {@link #destroyedFleets}.
     */
    public void setDestroyedFleetFilter(Predicate<String> destroyedFleets) {
        this.destroyedFleets = destroyedFleets == null ? id -> false : destroyedFleets;
    }

    /** The tombstone in force (diagnostics + tests). */
    public Predicate<String> destroyedFleetFilter() {
        return destroyedFleets;
    }

    /**
     * Called every frame on the host while the session is streaming.
     *
     * <p>The four steps are separately profiled through {@link CoopFrameProfiler}'s static seam: the
     * pump can only time the whole call, and "NPC replication costs 6 ms" is not an actionable
     * measurement when the four things inside it have nothing to do with each other. Every
     * {@code section*} call below is a static boolean read and a return when profiling is off.
     */
    public void tick() {
        long now = clockMillis.getAsLong();
        SectorAPI sector = sectorOrNull();
        if (sector == null) {
            return;
        }
        long t = CoopFrameProfiler.sectionStart();
        // First, before anything samples a position: run the guest's star system at the host's real
        // frame rate instead of the engine's once-per-60-frames stride, so what we ship below is a
        // full-fidelity simulation rather than a 1 Hz one. Falls back silently to the stride (and the
        // smoother in replicatedMotion) whenever it cannot or should not run.
        CoopFullFidelitySystemDriver.tick(sector);
        t = CoopFrameProfiler.sectionSplit(SECTION_SYSTEM_DRIVER, t);
        // Before sampling the population: vanilla only turns RouteManager routes into real fleets near
        // the *player* fleet, which on the host is never the guest. Publish the guest mirror as a
        // second presence so the forked RouteManager spawns (and keeps) fleets around it natively,
        // before this tick snapshots and ships the set.
        guestPresence.tick(sector, now);
        CoopFrameProfiler.sectionRecord(SECTION_GUEST_PRESENCE, t);
        if (now >= nextSetAtMillis) {
            long setStart = CoopFrameProfiler.sectionStart();
            try {
                sendSetIfChanged(sector, now);
            } catch (RuntimeException | LinkageError ex) {
                CoopLog.warn(CoopNpcFleetReplicator.class, "Failed to send NPC_FLEET_SET", ex);
            } finally {
                nextSetAtMillis = now + SET_SYNC_INTERVAL_MILLIS;
                CoopFrameProfiler.sectionRecord(SECTION_SEND_SET, setStart);
            }
        }
        if (motionCadence.shouldSend(streamClock.gameTimeMillis(), now, streamClock.isFrozen())) {
            long motionStart = CoopFrameProfiler.sectionStart();
            try {
                sendMotion(sector, now);
            } catch (RuntimeException | LinkageError ex) {
                CoopLog.warn(CoopNpcFleetReplicator.class, "Failed to send NPC_FLEET_MOTION", ex);
            } finally {
                CoopFrameProfiler.sectionRecord(SECTION_SEND_MOTION, motionStart);
            }
        }
    }

    /** Forget the last-sent hash so the next tick rebroadcasts the full set (session (re)start). */
    public void reset() {
        rearmFullBroadcast();
        loggedFleetHashes.clear();
        guestPresence.reset();
        motionSmoother.reset();
        motionCadence.reset();
        redundancyDepth = coop.net.CoopDatagramRedundancy.DEFAULT_DEPTH;
        radiusCache.clear();
        radiusCacheExpiresAtMillis = 0L;
        nextRangeLogAtMillis = 0L;
        oversizedRecordWarned = false;
        CoopFullFidelitySystemDriver.reset();
    }

    /**
     * The resume variant of {@link #reset()}: forgets the last-sent hashes so the next tick
     * rebroadcasts the full NPC set, without touching the guest's presence registration or any other
     * state the session was carrying before the drop. A resume must never unregister the guest from
     * the vanilla fleet managers, even for the width of one tick, because an unregistered guest is
     * exactly what lets those managers despawn the fleets around it.
     */
    public void rearmFullBroadcast() {
        lastSetHash = "";
        lastNearHash = "";
        lastSoftHash = "";
        // R13: a re-armed broadcast must also re-send the scope even if the cells did not move, so the
        // next tick compares against "nothing was ever sent" rather than the last scope.
        lastSentScope = "";
        nextSoftResendAtMillis = 0L;
        lastFleetCount = 0;
        lastSentFleetIds = Set.of();
        // A resume re-sends everything, so the diff base and the resync floor go with the hashes: the
        // next frame must be a whole set even if the guest's cell happens to look unchanged.
        lastCellBase = null;
        lastFullSetAtMillis = 0L;
        previousChunks.clear();
    }

    /**
     * Phase 15: forget the last-sent hash so the next tick rebroadcasts the full set even if nothing
     * structural changed. Called after a {@code BATTLE_RESULT} is reconciled — a set that still
     * hashes the same (a clean disengage with no losses) is exactly the signal the guest needs to
     * release the mirrors it froze pending reconciliation
     * ({@link CoopFleetMirrorRegistry#markPendingReconcile}), so the send must not be optimised away.
     */
    public void forceResendSet() {
        lastSetHash = "";
        // The structural trigger is the near hash, so clearing lastSetHash alone would no longer
        // force anything (2026-09-14). A cleared near hash can never equal a real one — even an empty
        // near set hashes to a non-empty digest — so the next tick sends.
        lastNearHash = "";
        nextSetAtMillis = 0L;
        // ...and that send may never be an increment: the guest is waiting for a frame it can
        // reconcile from scratch, so the diff base goes too (this wave).
        lastCellBase = null;
    }

    public String lastSetHash() {
        return lastSetHash;
    }

    public int lastFleetCount() {
        return lastFleetCount;
    }

    /**
     * Test-only: exposes the presence pass so a test can observe it without a live engine. Public
     * because {@code coop.net.CoopNetPumpTest} needs it across the package boundary to verify a resume
     * leaves the guest registered.
     */
    public CoopGuestPresence guestPresenceForTest() {
        return guestPresence;
    }

    /** Package-private, like the motion packer beside it, so the send triggers are testable. */
    void sendSetIfChanged(SectorAPI sector, long now) {
        List<CoopNpcFleetSnapshot> fleets = new ArrayList<>();
        LocationAPI hostLocation = hostCurrentLocation(sector);
        // Resolved once per send, not per fleet: the two fleets the captured action text has to
        // rewrite (see CoopNpcActionTextCapture's observer-rewrite section) plus the label the guest
        // has painted on its mirror of the host player.
        CampaignFleetAPI hostPlayerFleet = sector.getPlayerFleet();
        List<CampaignFleetAPI> guestMirrors = CoopGuestMirrorHandle.all();
        CampaignFleetAPI guestMirror = guestMirrors.isEmpty() ? null : guestMirrors.get(0);
        String hostPlayerLabel = CoopPresenceIndicator.presenceLabel(sessionState.localName());
        // R13: the cells this frame speaks for — the host player's location and the guest mirror's.
        // Unreadable (neither observer can say where it is) means no scope at all, which the receiver
        // reads as the whole sector: the pre-R13 behaviour, and the bounded-cost direction to fail in.
        List<CampaignFleetAPI> observers = playerObservers(sector, guestMirrors);
        Set<String> observerLocationIds = observerLocationIds(observers);
        Set<String> scope = observerLocationIds.isEmpty() ? null : observerLocationIds;
        String hyperspaceId = hyperspaceLocationKey(sector);
        // 2026-09-13: inflate before capture, not after. See inflateForGuestIfNeeded.
        int[] inflationBudget = {MAX_GUEST_INFLATIONS_PER_SET};
        expireRadiusCache(now);
        forEachReplicatedFleet(sector, fleet -> {
            // A fleet a battle report had this host despawn is gone for good: the engine may still
            // list it for a frame, and a capture taken before the despawn can be in hand, but the set
            // is the guest's only source of mirrors and it may only ever shrink a fleet away.
            if (destroyedFleets.test(safeId(fleet))) {
                return;
            }
            if (!inSendScope(fleet, scope, hyperspaceId, observers, lastSentFleetIds.contains(safeId(fleet)))) {
                return;
            }
            inflateForGuestIfNeeded(fleet, guestMirrors, inflationBudget);
            fleets.add(toSnapshot(fleet, hostLocation, hostPlayerFleet, guestMirror, hostPlayerLabel));
        });
        // 2026-09-14 (S4-C remainder): the send decision is scoped to where the players are, not to
        // the whole sector. Same observer resolution the motion filter uses; since R13 the payload is
        // the same scope, so "near" and "sent" are the same set of fleets.
        SetTriggers triggers = computeTriggers(fleets,
                observerLocationIds,
                lastNearHash.isEmpty() ? null : lastSentFleetIds);
        String scopeIdentity = scopeKey(scope);
        boolean structuralChanged = !triggers.nearHash().equals(lastNearHash)
                || !scopeIdentity.equals(lastSentScope);
        boolean softChanged = !triggers.softHash().equals(lastSoftHash);
        if (!shouldSendSet(structuralChanged, softChanged, now, nextSoftResendAtMillis)) {
            return;
        }
        // This wave: the frame is an increment when the change since the last send is smaller than the
        // cell and nothing about it needs the whole set — see CoopNpcCellDelta for the seven fallbacks.
        CoopNpcCellDelta.Plan plan = CoopNpcCellDelta.plan(lastCellBase, fleets, scope,
                sessionState.handshakeValidated(), now, lastFullSetAtMillis);
        CoopNpcFleetSetSnapshot set = plan.frame();
        service.send(CoopMessages.npcFleetSet(
                sessionState.sessionId(), service.nextSeq(), now,
                streamClock.gameTimeMillis(), plan.body()));
        lastSetHash = set.setHash();
        Set<String> sentIds = new HashSet<>(fleets.size());
        for (CoopNpcFleetSnapshot fleet : fleets) {
            sentIds.add(fleet.coopFleetId());
        }
        lastSentFleetIds = sentIds;
        lastNearHash = triggers.nearHash();
        lastSoftHash = triggers.softHash();
        lastSentScope = scopeIdentity;
        // Every send resets the floor, structural or not: the set that just went out carried the
        // current health and action text, so the next soft-only send is a full interval away either
        // way.
        nextSoftResendAtMillis = now + SOFT_RESYNC_INTERVAL_MILLIS;
        lastFleetCount = fleets.size();
        // The base is what the guest now holds — for an increment that is the whole cell, not the
        // carried slice, because the frames it did not mention left their mirrors untouched.
        lastCellBase = CoopNpcCellDelta.base(CoopNpcCellDelta.cellKey(scope), fleets);
        if (!plan.delta()) {
            lastFullSetAtMillis = now;
        }
        CoopLog.info(CoopNpcFleetReplicator.class,
                "Coop sent NPC_FLEET_SET fleets=" + fleets.size()
                        + " scope=" + describeScope(scope)
                        + " trigger=" + (structuralChanged ? "structural" : "soft"));
        if (plan.delta()) {
            logCellDelta(scope, plan);
        } else {
            logCellFallback(scope, plan);
        }
        reportRosterChanges(fleets);
    }

    /**
     * One line per increment: the cell, what it carried and what it dropped. {@code added} counts the
     * ids the base did not hold at all and {@code changed} the ones it held with different content —
     * both ride the frame as bodies, and the split is the difference between "a fleet appeared" and
     * "a fleet moved a field", which is what a log reader is trying to tell apart.
     */
    private static void logCellDelta(Set<String> scope, CoopNpcCellDelta.Plan plan) {
        CoopLog.info(CoopNpcFleetReplicator.class,
                "Coop NPC cell delta cell=" + CoopNpcCellDelta.cellKey(scope)
                        + " added=" + plan.added()
                        + " removed=" + plan.removed().size()
                        + " changed=" + plan.changed()
                        + " bytes=" + plan.body().length());
    }

    /**
     * One line per fallback, naming the reason the frame is the whole cell. {@code reason} is a
     * {@code CoopNpcCellDelta} constant, so a log reader can grep the six cases apart.
     */
    private static void logCellFallback(Set<String> scope, CoopNpcCellDelta.Plan plan) {
        CoopLog.info(CoopNpcFleetReplicator.class,
                "Coop NPC cell full cell=" + CoopNpcCellDelta.cellKey(scope)
                        + " reason=" + plan.reason()
                        + " fleets=" + plan.frame().fleets().size());
    }

    /** The scope as it reads in the send log: the cell ids, or {@code world} for an unscoped frame. */
    static String describeScope(Set<String> scope) {
        if (scope == null || scope.isEmpty()) {
            return "world";
        }
        List<String> ids = new ArrayList<>(scope);
        ids.sort(null);
        return "{" + String.join(",", ids) + "}";
    }

    /**
     * The comparable form of a scope: the cell ids sorted, or {@code ""} when the frame has none.
     * Compared against {@link #lastSentScope} so a player jumping between systems sends the new
     * scope even when the fleets in it happen to hash the same.
     */
    static String scopeKey(Set<String> scope) {
        if (scope == null || scope.isEmpty()) {
            return "";
        }
        List<String> ids = new ArrayList<>(scope);
        ids.removeIf(id -> id == null || id.isEmpty());
        ids.sort(null);
        return String.join("\n", ids);
    }

    /**
     * Whether a fleet belongs in this frame (R13).
     *
     * <p>Unscoped means the frame is the whole sector, which is what an unreadable observer set
     * degrades to. Otherwise the fleet's location has to be one of the scope's cells, and then:
     * <ul>
     *   <li><b>a star system is unbounded</b> — the cell is the system itself, so a fleet 200,000 su
     *       across it is as shared as one beside the player (that is the point of the cell rule);</li>
     *   <li><b>hyperspace is a radius</b> — the same {@link #streamRadius} the motion filter uses,
     *       widened by {@link #SCOPE_KEEP_MARGIN} for a fleet the guest already mirrors so a fleet
     *       hovering at the edge does not create and drop a mirror (a full set each time) per
     *       crossing.</li>
     * </ul>
     */
    private boolean inSendScope(CampaignFleetAPI fleet, Set<String> scope, String hyperspaceId,
                                List<CampaignFleetAPI> observers, boolean alreadyMirrored) {
        if (scope == null || scope.isEmpty()) {
            return true;
        }
        LocationAPI loc = safeContainingLocation(fleet);
        String locationId = CoopLocations.keyOf(loc);
        if (locationId == null || !scope.contains(locationId)) {
            return false;
        }
        boolean hyperspace = hyperspaceId != null && hyperspaceId.equals(locationId);
        boolean withinRange = hyperspace
                && withinStreamRange(observers, fleet, loc, scopeRadiusScale(alreadyMirrored));
        return isInScope(locationId, hyperspace, withinRange, scope);
    }

    /**
     * The pure half of {@link #inSendScope}: is a fleet at {@code locationId} inside a scope. Kept
     * separate so the cell rule (a system is unbounded, hyperspace is a radius) is testable without a
     * sector, the way {@link #withinRange} is.
     *
     * @param hyperspace whether the fleet's location is hyperspace
     * @param withinRange the caller's radius answer for it (only consulted in hyperspace)
     * @param scope the frame's cells, null/empty for an unscoped whole-world frame
     */
    static boolean isInScope(String locationId, boolean hyperspace, boolean withinRange,
                             Set<String> scope) {
        if (scope == null || scope.isEmpty()) {
            return true;
        }
        if (locationId == null || !scope.contains(locationId)) {
            return false;
        }
        return !hyperspace || withinRange;
    }

    /** The interest radius multiplier for a fleet in this frame; see {@link #SCOPE_KEEP_MARGIN}. */
    static float scopeRadiusScale(boolean alreadyMirrored) {
        return alreadyMirrored ? SCOPE_KEEP_MARGIN : 1f;
    }

    /**
     * The send decision, split out pure so it is testable without an engine. A structural change goes
     * out immediately (that is the Phase 9 contract the guest's add/dispose reconciliation and the
     * freeze release depend on) — since 2026-09-14 "structural" means {@link #computeTriggers}' near
     * hash, i.e. structural state in a location an observer is in; a health-only change waits for the
     * {@link #SOFT_RESYNC_INTERVAL_MILLIS} floor, because a sector full of repairing fleets would
     * otherwise put a full set on the wire every single tick.
     */
    static boolean shouldSendSet(boolean structuralChanged, boolean healthChanged, long now,
                                 long nextSoftResendAtMillis) {
        return structuralChanged || (healthChanged && now >= nextSoftResendAtMillis);
    }

    /** The two hashes {@link #sendSetIfChanged} compares, so the pair is always built the same way. */
    record SetTriggers(String nearHash, String softHash) {
    }

    /**
     * Partitions a tick's fleets into the immediate trigger and the rate-limited one (2026-09-14,
     * finding S4-C remainder). Pure: the observer locations go in as ids, so the whole near/far rule
     * is testable without a sector.
     *
     * <p>A fleet is <em>near</em> when its {@code locationId} is one of the observers' — the host
     * player fleet's and the guest mirror's, hyperspace included, which is the same pair and the same
     * accessors the 10 Hz motion filter uses. Near fleets keep the Phase 9 contract: spawn, despawn,
     * jump, rename, faction or transponder change and roster edits all put a set on the wire in the
     * frame they happen. Far fleets do the same things constantly in systems neither player has ever
     * visited (measured 2026-09-14: 12 structural sends in 28 s with both players parked, all of them
     * far), and none of it is observable, so their structural state rides the 10 s soft floor.
     *
     * <p>Note what is <em>not</em> partitioned any more (R13): the message. It used to carry every
     * fleet, because the guest's reconciliation disposed any mirror the set omitted. Since R13 the
     * payload is the same scope the partition is computed over — {@code sendSetIfChanged} hands this
     * method only the fleets of the observers' cells and the frame names those cells — so the two
     * halves agree: "near" is what is sent, and the receiver disposes only within the scope it is
     * told about.</p>
     */
    static SetTriggers computeTriggers(List<CoopNpcFleetSnapshot> fleets,
                                       Set<String> observerLocationIds) {
        return computeTriggers(fleets, observerLocationIds, null);
    }

    static SetTriggers computeTriggers(List<CoopNpcFleetSnapshot> fleets,
                                       Set<String> observerLocationIds,
                                       Set<String> previouslySentIds) {
        return new SetTriggers(
                CoopNpcFleetSetSnapshot.computeNearHash(fleets, observerLocationIds, previouslySentIds),
                CoopNpcFleetSetSnapshot.computeSoftHash(fleets, observerLocationIds));
    }

    /**
     * {@link CoopDebug}-gated roster diagnostic: one line per fleet whose {@code fleetHash} changed
     * (and one on first capture), naming what the host actually read off the live {@code FleetData}.
     * The guest prints the matching line from {@code CoopFleetMirror#rebuildRoster}, so a divergence
     * between "what the host says the fleet is" and "what the guest built" is a two-line diff in the
     * logs rather than an in-game errand.
     *
     * <p>Cheap by construction: it only runs on the branch that just decided the whole set changed,
     * and inside that it only prints the fleets whose own roster moved. Dormant otherwise — the
     * per-fleet hash map is not even maintained when diagnostics are off.
     */
    private void reportRosterChanges(List<CoopNpcFleetSnapshot> fleets) {
        if (!CoopDebug.diagnosticsEnabled()) {
            if (!loggedFleetHashes.isEmpty()) {
                loggedFleetHashes.clear();
            }
            return;
        }
        Set<String> present = new HashSet<>();
        for (CoopNpcFleetSnapshot fleet : fleets) {
            String id = fleet.coopFleetId();
            present.add(id);
            String previous = loggedFleetHashes.put(id, fleet.fleetHash());
            if (fleet.fleetHash().equals(previous)) {
                continue;
            }
            CoopLog.info(CoopNpcFleetReplicator.class, "Coop host fleet roster coopFleetId=" + id
                    + " name=" + fleet.name() + " faction=" + fleet.factionId()
                    + " ships=" + fleet.members().size()
                    + " [" + CoopRosterSummary.ofMembers(fleet.members()) + "]"
                    + " fleetHash=" + fleet.fleetHash());
        }
        loggedFleetHashes.keySet().retainAll(present);
    }

    private void sendMotion(SectorAPI sector, long now) {
        // O(1) handle, not a sector scan: this runs at 10 Hz and wants the same fleets the presence
        // pass already resolved (see CoopGuestMirrorHandle).
        List<CampaignFleetAPI> guestMirrors = CoopGuestMirrorHandle.all();
        List<CampaignFleetAPI> observers = playerObservers(sector, guestMirrors);
        if (observers.isEmpty()) {
            return;
        }
        Set<String> playerLocations = observerLocationIds(observers);
        if (playerLocations.isEmpty()) {
            return;
        }
        expireRadiusCache(now);
        List<CoopNpcFleetMotion> motions = new ArrayList<>();
        LocationAPI hostLocation = hostCurrentLocation(sector);
        int[] filtered = new int[1];
        forEachReplicatedFleet(sector, fleet -> {
            if (destroyedFleets.test(safeId(fleet))) {
                return;
            }
            LocationAPI loc = fleet.getContainingLocation();
            if (loc == null || !playerLocations.contains(CoopLocations.keyOf(loc))) {
                return;
            }
            if (!withinStreamRange(observers, fleet, loc)) {
                filtered[0]++;
                return;
            }
            CoopNpcFleetMotionSmoother.Motion motion = replicatedMotion(fleet, loc, hostLocation);
            motions.add(new CoopNpcFleetMotion(fleet.getId(), CoopLocations.keyOf(loc),
                    motion.x(), motion.y(), motion.velocityX(), motion.velocityY(),
                    CoopSensorSync.capture(fleet)));
        });
        reportRangeFilter(now, motions.size(), filtered[0]);
        if (motions.isEmpty()) {
            previousChunks.clear();
            return;
        }
        sendMotionChunks(motions);
    }

    // ---- Phase 20 M4: MTU-safe chunking ----------------------------------------------------------

    /**
     * One chunk index's previous send: its batch, the already-encoded full section that batch will
     * ride as next tick's redundant copy, and the stamps that section went out under.
     *
     * <p>{@code fullBody} is carried rather than recomputed (red-team C10). The packer below already
     * encodes every record in full form to size it -- that is what {@code fullCost} measures -- and
     * the old code threw those strings away, then called {@code encodeFullSection} on the same batch
     * one tick later, encoding every replicated fleet twice per tick for nothing.
     */
    private record MotionChunk(List<CoopNpcFleetMotion> motions, String fullBody,
                               long epoch, long gameTimeMillis) {
    }

    /**
     * Packs the tick's motion records into as many chunk datagrams as it takes for every
     * <em>composed</em> datagram — envelope, the redundant full section, and the delta section
     * together — to stay within {@link CoopNetService#MAX_DATAGRAM_BYTES}.
     *
     * <p>Fit is measured, not estimated ({@link CoopMessages#datagramBytes}): the budget exists to
     * keep a datagram inside one IP packet, and an estimate that is one byte optimistic fragments the
     * packet it was supposed to protect. All chunks of a tick share one epoch — the receiver's
     * watermark accepts an equal epoch for a chunk it has not seen — so they may arrive in any order.
     *
     * <p><b>Why a chunk is packed to a fraction of the budget in FULL form.</b> Sizing a chunk against
     * only the datagram it is going out in is a trap that takes a tick to spring: this tick's batch is
     * <em>next</em> tick's redundant full section, so a chunk packed to fill the budget on its own
     * guarantees an over-budget datagram the moment it acquires a baseline. The stable invariant is
     * therefore per chunk — {@code overhead + (depth + 1) * fullFormBytes <= budget} — which makes any
     * {@code depth + 1} consecutive sends of a chunk fit together, since a delta section is never
     * larger than the full form of the same records. At the default depth of 1 that is the original
     * half-budget rule; at the Phase 29 M2 loss depth of 2 it is a third, so a chunk simply carries
     * fewer fleets rather than the datagram escalating onto TCP.
     */
    void sendMotionChunks(List<CoopNpcFleetMotion> motions) {
        String token = CoopMessages.wireToken(sessionState.sessionId());
        String senderId = CoopMessages.wireToken(sessionState.localPlayerId());
        long epoch = streamClock.nextEpoch();
        long gameTimeMillis = streamClock.gameTimeMillis();
        Map<Integer, ArrayDeque<MotionChunk>> next = new HashMap<>();
        int index = 0;
        int chunk = 0;
        while (index < motions.size()) {
            ArrayDeque<MotionChunk> held = previousChunks.get(chunk);
            List<MotionChunk> previousSends = held == null ? List.of() : new ArrayList<>(held);
            // The delta baseline is the newest held send: the section physically before the current
            // one in the packet, which is what the receiver resolves the delta against.
            MotionChunk previous = previousSends.isEmpty()
                    ? null : previousSends.get(previousSends.size() - 1);
            Map<String, CoopNpcFleetMotion> baseline = previous == null
                    ? Map.of() : indexById(previous.motions());
            int overhead = composedOverheadBytes(token, senderId, chunk, previousSends, epoch,
                    gameTimeMillis) + STAMP_GROWTH_SLACK_BYTES;
            int used = overhead + CoopNpcFleetMotion.MODE_DELTA.length();
            for (MotionChunk heldSend : previousSends) {
                used += CoopMessages.utf8Length(heldSend.fullBody());
            }
            // The full-form size of what this chunk is taking, which is what it will cost as next
            // tick's baseline section.
            int fullForm = CoopNpcFleetMotion.MODE_FULL.length();
            StringBuilder delta = new StringBuilder(512).append(CoopNpcFleetMotion.MODE_DELTA);
            // Built alongside the delta out of the full-form records the sizing pass already
            // encodes; this is what the chunk hands the next tick as its baseline section.
            StringBuilder full = new StringBuilder(512).append(CoopNpcFleetMotion.MODE_FULL);
            List<CoopNpcFleetMotion> taken = new ArrayList<>();
            while (index < motions.size()) {
                CoopNpcFleetMotion motion = motions.get(index);
                String record = CoopNpcFleetMotion.encodeRecord(motion,
                        baseline.get(motion.coopFleetId()));
                String fullRecord = CoopNpcFleetMotion.encodeRecord(motion, null);
                int cost = 1 + CoopMessages.utf8Length(record);
                int fullCost = 1 + CoopMessages.utf8Length(fullRecord);
                int budget = service.datagramPlaintextBudget();
                boolean overNow = used + cost > budget;
                boolean overNextTick = overhead + (redundancyDepth + 1) * (fullForm + fullCost)
                        > budget;
                if (!taken.isEmpty() && (overNow || overNextTick)) {
                    break;
                }
                delta.append('\n').append(record);
                full.append('\n').append(fullRecord);
                used += cost;
                fullForm += fullCost;
                taken.add(motion);
                index++;
                if (used > service.datagramPlaintextBudget()) {
                    // A single record that does not fit on its own. Impossible with today's field
                    // set (a record is ~70 B), so this is a format change nobody sized — ship it and
                    // let the transport's own cap and the escalation path decide, but say so once.
                    warnOversizedMotionRecord(used);
                    break;
                }
            }
            stateStreamSink.send(coop.net.CoopDatagramRedundancy.composeWithBaselines(
                    token, senderId, CoopMessages.Type.NPC_FLEET_MOTION,
                    baselineSections(previousSends, chunk),
                    epoch, gameTimeMillis, chunk, delta.toString()));
            ArrayDeque<MotionChunk> updated = new ArrayDeque<>(previousSends);
            updated.addLast(new MotionChunk(taken, full.toString(), epoch, gameTimeMillis));
            while (updated.size() > redundancyDepth) {
                updated.removeFirst();
            }
            next.put(chunk, updated);
            chunk++;
        }
        // Chunks the tick no longer fills must not keep a stale baseline: the next tick that reaches
        // that index would delta-code against a batch from an arbitrary point in the past.
        previousChunks.clear();
        previousChunks.putAll(next);
    }

    /** The held sends as wire sections carrying their full bodies, oldest first. */
    private static List<CoopMessages.DatagramSection> baselineSections(List<MotionChunk> previousSends,
                                                                      int chunk) {
        List<CoopMessages.DatagramSection> sections = new ArrayList<>(previousSends.size());
        for (MotionChunk send : previousSends) {
            sections.add(new CoopMessages.DatagramSection(send.epoch(), send.gameTimeMillis(),
                    chunk, send.fullBody()));
        }
        return sections;
    }

    /** The composed datagram's size with every body empty; adding the body lengths is then exact. */
    private static int composedOverheadBytes(String token, String senderId, int chunk,
                                             List<MotionChunk> previousSends, long epoch,
                                             long gameTimeMillis) {
        List<CoopMessages.DatagramSection> probe = new ArrayList<>(previousSends.size() + 1);
        for (MotionChunk send : previousSends) {
            probe.add(new CoopMessages.DatagramSection(send.epoch(), send.gameTimeMillis(), chunk, ""));
        }
        probe.add(new CoopMessages.DatagramSection(epoch, gameTimeMillis, chunk, ""));
        return CoopMessages.datagramBytes(token, senderId,
                CoopMessages.Type.NPC_FLEET_MOTION, probe);
    }

    private void warnOversizedMotionRecord(int bytes) {
        if (oversizedRecordWarned) {
            return;
        }
        oversizedRecordWarned = true;
        CoopLog.warn(CoopNpcFleetReplicator.class, "Coop a single NPC_FLEET_MOTION record composes to "
                + bytes + " B, above the " + CoopNetService.MAX_DATAGRAM_BYTES
                + " B budget; it cannot be chunked further");
    }

    private static Map<String, CoopNpcFleetMotion> indexById(List<CoopNpcFleetMotion> motions) {
        Map<String, CoopNpcFleetMotion> byId = new HashMap<>(Math.max(4, motions.size() * 2));
        for (CoopNpcFleetMotion motion : motions) {
            byId.put(motion.coopFleetId(), motion);
        }
        return byId;
    }

    // ---- Phase 20 M4: motion range filter --------------------------------------------------------

    /** True when any observer in the fleet's own location is close enough to be streamed its motion. */
    private boolean withinStreamRange(List<CampaignFleetAPI> observers, CampaignFleetAPI fleet,
                                      LocationAPI loc) {
        return withinStreamRange(observers, fleet, loc, 1f);
    }

    /**
     * {@link #withinStreamRange(List, CampaignFleetAPI, LocationAPI)} with the radius scaled, which
     * only the R13 scope uses: a fleet the guest already mirrors is kept until it is
     * {@link #SCOPE_KEEP_MARGIN} times the streaming radius out.
     */
    private boolean withinStreamRange(List<CampaignFleetAPI> observers, CampaignFleetAPI fleet,
                                      LocationAPI loc, float radiusScale) {
        Vector2f target = safeLocation(fleet);
        if (target == null) {
            // No position to compare: stream it rather than silently freeze a mirror.
            return true;
        }
        for (CampaignFleetAPI observer : observers) {
            LocationAPI observerLoc = safeContainingLocation(observer);
            if (observerLoc == null || !Objects.equals(CoopLocations.keyOf(loc),
                    CoopLocations.keyOf(observerLoc))) {
                continue;
            }
            Vector2f eye = safeLocation(observer);
            if (eye == null) {
                continue;
            }
            if (withinRange(eye.x, eye.y, target.x, target.y,
                    cachedRadius(observer, fleet) * radiusScale)) {
                return true;
            }
        }
        return false;
    }

    /** The streaming radius for one detection range; see {@link #RANGE_FLOOR_SU}. */
    static float streamRadius(float maxSensorRangeToDetect) {
        if (!Float.isFinite(maxSensorRangeToDetect) || maxSensorRangeToDetect <= 0f) {
            return RANGE_FLOOR_SU;
        }
        return Math.max(RANGE_FLOOR_SU, RANGE_MARGIN * maxSensorRangeToDetect);
    }

    /** Squared-distance test; pure so the filter's arithmetic is testable without a sector. */
    static boolean withinRange(float observerX, float observerY, float targetX, float targetY,
                               float radius) {
        float dx = observerX - targetX;
        float dy = observerY - targetY;
        return dx * dx + dy * dy <= radius * radius;
    }

    /**
     * The (observer, target) pair this cache is keyed by. A record rather than the concatenated
     * {@code "a->b"} string it replaced (red-team C10): this runs at 10 Hz for every observer-fleet
     * pair in a location, and the string form allocated a builder plus a String per lookup, on the
     * hot path, purely to be hashed and thrown away.
     */
    private record RadiusKey(String observerId, String targetId) {
    }

    private float cachedRadius(CampaignFleetAPI observer, CampaignFleetAPI fleet) {
        RadiusKey key = new RadiusKey(safeId(observer), safeId(fleet));
        Float cached = radiusCache.get(key);
        if (cached != null) {
            return cached;
        }
        float radius = streamRadius(maxSensorRangeToDetect(observer, fleet));
        radiusCache.put(key, radius);
        return radius;
    }

    /** Whole-cache expiry rather than per-entry: one comparison per tick, and it cannot leak. */
    private void expireRadiusCache(long now) {
        if (now < radiusCacheExpiresAtMillis) {
            return;
        }
        radiusCache.clear();
        radiusCacheExpiresAtMillis = now + RADIUS_CACHE_MILLIS;
    }

    private static float maxSensorRangeToDetect(CampaignFleetAPI observer, CampaignFleetAPI target) {
        try {
            return observer.getMaxSensorRangeToDetect(target);
        } catch (RuntimeException | LinkageError ex) {
            return -1f;
        }
    }

    /**
     * One line a minute naming how much the filter is actually saving; {@link CoopDebug}-gated
     * because this runs at 10 Hz and a per-tick count would be a log flood.
     */
    private void reportRangeFilter(long now, int eligible, int filtered) {
        if (!CoopDebug.diagnosticsEnabled()) {
            nextRangeLogAtMillis = 0L;
            return;
        }
        if (now < nextRangeLogAtMillis) {
            return;
        }
        nextRangeLogAtMillis = now + RANGE_LOG_INTERVAL_MILLIS;
        CoopLog.info(CoopNpcFleetReplicator.class, "Coop motion range filter eligible=" + eligible
                + " filtered=" + filtered + " (floor=" + (int) RANGE_FLOOR_SU + "su margin="
                + RANGE_MARGIN + "x)");
    }

    // ---- 2026-09-13: inflating for the guest observer ---------------------------------------------

    /**
     * Inflates a deflated NPC fleet the <em>guest</em> has brought into range, before its roster is
     * captured for the set.
     *
     * <p>The bug this closes: a fleet the host player has never been near since the save loaded is
     * still deflated ({@code getInflater() != null && !isInflated()}) — stock hulls, no d-mods, the
     * variants worldgen wrote rather than the ones the fleet will actually fly. That is what went on
     * the wire, and it was stable, so the guest's mirror matched. Then the fleet engaged the
     * <em>guest</em>: vanilla inflates a fleet as it commits to an encounter, the host's structural
     * {@code fleetHash} flipped 617 ms after {@code ENGAGE_GUEST} went out, and the guest tore down
     * and rebuilt its mirror's roster 7 ms after its encounter dialog had opened — every ship in that
     * dialog read 0% CR (see {@link CoopFleetMirror#syncRosterNow} for the receiving half).
     *
     * <p>Inflating here is not a workaround, it is what vanilla already does for a player at
     * composition-detail visibility; the guest is a player too, it simply is not the one the engine
     * knows about. Once inflated, {@link CoopInflationLatch} keeps the real fit across any later
     * deflation, so the hash stops flipping at the worst possible moment.
     *
     * <p>Scoped to the guest observer on purpose. A fleet inside the host player's own range is
     * inflated by the engine anyway, so this only pays for the fleets nothing else would cover, and
     * it never touches a fleet with no inflater, a player fleet or a mirror (those never reach here —
     * {@link #forEachReplicatedFleet} filters them). Budgeted per tick; never fatal.
     */
    private void inflateForGuestIfNeeded(CampaignFleetAPI fleet,
                                         List<CampaignFleetAPI> guestObservers, int[] budget) {
        if (guestObservers.isEmpty() || budget[0] <= 0) {
            return;
        }
        boolean hasInflater;
        boolean alreadyInflated;
        try {
            hasInflater = fleet.getInflater() != null;
            alreadyInflated = fleet.isInflated();
        } catch (RuntimeException | LinkageError ignored) {
            // Same degradation as capturesRealFit: a fleet that cannot answer is left alone.
            return;
        }
        if (!shouldInflateForGuest(hasInflater, alreadyInflated, budget[0])) {
            return;
        }
        LocationAPI loc = safeContainingLocation(fleet);
        if (loc == null || !withinStreamRange(guestObservers, fleet, loc)) {
            return;
        }
        budget[0]--;
        try {
            fleet.inflateIfNeeded();
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNpcFleetReplicator.class,
                    "Coop could not inflate a fleet for the guest; its mirror will carry the stock"
                            + " fit until the host makes contact", ex);
            return;
        }
        if (CoopDebug.diagnosticsEnabled()) {
            try {
                CoopLog.info(CoopNpcFleetReplicator.class, "Coop host inflated fleet for the guest"
                        + " coopFleetId=" + safeId(fleet) + " name="
                        + (fleet.getName() == null ? "" : fleet.getName()));
            } catch (RuntimeException ignored) {
                // A diagnostic must never break the send it is reporting on.
            }
        }
    }

    /**
     * The decision on its own, pure so the budget and the two engine flags are testable without a
     * sector. Range is deliberately <em>not</em> part of it: that test needs live positions and is
     * already covered by {@link #withinStreamRange}.
     */
    static boolean shouldInflateForGuest(boolean hasInflater, boolean alreadyInflated,
                                         int remainingBudget) {
        return hasInflater && !alreadyInflated && remainingBudget > 0;
    }

    private CoopNpcFleetSnapshot toSnapshot(CampaignFleetAPI fleet, LocationAPI hostLocation,
                                            CampaignFleetAPI hostPlayerFleet,
                                            CampaignFleetAPI guestMirror, String hostPlayerLabel) {
        LocationAPI loc = fleet.getContainingLocation();
        CoopNpcFleetMotionSmoother.Motion motion = replicatedMotion(fleet, loc, hostLocation);
        return CoopNpcFleetSnapshot.create(
                fleet.getId(),
                factionId(fleet),
                fleet.getName() == null ? "" : fleet.getName(),
                loc == null ? "" : CoopLocations.keyOf(loc),
                motion.x(), motion.y(),
                motion.velocityX(), motion.velocityY(),
                transponderOn(fleet),
                CoopSensorSync.capture(fleet),
                // Phase 9b: the tooltip's action line ("travelling to Jangala", "pursuing your
                // fleet"). Stubbed "" from Phase 9 until 2026-08-20 — the guest mirror has no AI
                // state to derive it from, so it has to ride the wire.
                CoopNpcActionTextCapture.capture(fleet, hostPlayerFleet, guestMirror, hostPlayerLabel),
                CoopFleetSnapshotFactory.captureMembersWithoutOfficers(fleet));
    }

    /**
     * The axis NPC motion segments are measured on: stream (game) time, the same axis the samples are
     * stamped with and the same one the receiver's cursor runs on.
     *
     * <p>It used to be the pump's wall clock, and that was a unit error (2026-09-04). The smoother
     * derives a velocity as {@code segment delta / segment seconds}, and the receiver's Hermite
     * multiplies that velocity by a stream-time interval to build its tangents. Under fast-forward a
     * wall-measured stride is FF times shorter than the game-time stride it covers, so every
     * non-full-fidelity fleet went on the wire at FF times its true speed: tangents several times the
     * chord, a mirror that runs ahead early in each segment and behind late, and a {@code setVelocity}
     * that pulses at the sample rate. Measuring both ends on the same clock removes the factor, and
     * makes {@link CoopNpcFleetMotionSmoother}'s MIN/MAX segment constants game-time values matching
     * the engine's own stride.
     */
    long motionSampleClockMillis() {
        return streamClock.gameTimeMillis();
    }

    /**
     * The position/velocity to put on the wire for one fleet.
     *
     * <p>Fleets in the host's current location are reported verbatim: the engine advances that
     * location every frame at the real timestep, so the raw values are already smooth and adding an
     * interpolation delay would only cost latency. Everywhere else the engine advances the location
     * once every 60 frames with a 60x timestep (see {@link CoopNpcFleetMotionSmoother}), which is
     * what makes NPC fleets teleport on a guest standing in a system the host is not in — those go
     * through the smoother.
     *
     * <p>A system {@link CoopFullFidelitySystemDriver} is currently driving is reported verbatim for
     * the same reason the host's own location is: it is being advanced every frame at the real
     * timestep, so there is no staircase left to interpolate away and smoothing would only cost a
     * stride of latency. The smoother stays in place for every case the driver does not cover — kill
     * switch off, resolve failure, guest in hyperspace, or any other non-current location.
     *
     * <p>The smoother is clocked on {@link #motionSampleClockMillis()}, not on the wall clock.
     */
    private CoopNpcFleetMotionSmoother.Motion replicatedMotion(CampaignFleetAPI fleet, LocationAPI loc,
                                                               LocationAPI hostLocation) {
        Vector2f pos = fleet.getLocation();
        Vector2f vel = fleet.getVelocity();
        float x = pos == null ? 0f : pos.x;
        float y = pos == null ? 0f : pos.y;
        float vx = vel == null ? 0f : vel.x;
        float vy = vel == null ? 0f : vel.y;
        if (loc == null || (hostLocation != null && loc == hostLocation) || isFullFidelityDriven(loc)) {
            return new CoopNpcFleetMotionSmoother.Motion(x, y, vx, vy);
        }
        try {
            return motionSmoother.smooth(fleet.getId(), CoopLocations.keyOf(loc), x, y, vx, vy,
                    motionSampleClockMillis());
        } catch (RuntimeException | LinkageError ex) {
            return new CoopNpcFleetMotionSmoother.Motion(x, y, vx, vy);
        }
    }

    /** True while {@link CoopFullFidelitySystemDriver} is advancing this location at the real rate. */
    private static boolean isFullFidelityDriven(LocationAPI loc) {
        String driven = CoopFullFidelitySystemDriver.drivenLocationId();
        return !driven.isEmpty() && driven.equals(CoopLocations.keyOf(loc));
    }

    private static LocationAPI hostCurrentLocation(SectorAPI sector) {
        try {
            return sector.getCurrentLocation();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    /**
     * The cross-client key of hyperspace (R13): the one location whose cell is a radius rather than
     * the whole location. Read from the engine rather than hardcoded, because it is the peer's key
     * that has to match, and that is whatever {@link CoopLocations#keyOf} produces for it.
     */
    private static String hyperspaceLocationKey(SectorAPI sector) {
        try {
            return CoopLocations.keyOf(sector.getHyperspace());
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    /**
     * The two fleets that define "where a player is": the host's own fleet and the Phase 8 guest
     * mirror. Since Phase 20 M4 the motion filter needs the fleets themselves, not just their
     * location ids — the streaming radius is derived per (observer, target) pair from the engine's
     * detection math.
     */
    private static List<CampaignFleetAPI> playerObservers(SectorAPI sector,
                                                          List<CampaignFleetAPI> guestMirrors) {
        List<CampaignFleetAPI> observers = new ArrayList<>(1 + (guestMirrors == null ? 0 : guestMirrors.size()));
        try {
            CampaignFleetAPI player = sector.getPlayerFleet();
            if (player != null) {
                observers.add(player);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // best-effort
        }
        if (guestMirrors != null) {
            for (CampaignFleetAPI mirror : guestMirrors) {
                if (mirror != null) {
                    observers.add(mirror);
                }
            }
        }
        return observers;
    }

    private static Set<String> observerLocationIds(List<CampaignFleetAPI> observers) {
        Set<String> ids = new HashSet<>();
        for (CampaignFleetAPI observer : observers) {
            LocationAPI loc = safeContainingLocation(observer);
            if (loc != null) {
                ids.add(CoopLocations.keyOf(loc));
            }
        }
        return ids;
    }

    private static LocationAPI safeContainingLocation(CampaignFleetAPI fleet) {
        try {
            return fleet.getContainingLocation();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private static Vector2f safeLocation(CampaignFleetAPI fleet) {
        try {
            return fleet.getLocation();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private static String safeId(CampaignFleetAPI fleet) {
        try {
            String id = fleet.getId();
            return id == null ? "" : id;
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /** Iterates every real NPC fleet: not the local player, not a coop mirror, not a station. */
    private void forEachReplicatedFleet(SectorAPI sector, Consumer<CampaignFleetAPI> consumer) {
        CampaignFleetAPI player = sector.getPlayerFleet();
        CoopLocations.forEach(sector, loc -> {
            for (CampaignFleetAPI fleet : loc.getFleets()) {
                if (fleet == null || fleet == player) {
                    continue;
                }
                if (isCoopMirror(fleet) || fleet.isStationMode()
                        || coop.ambient.CoopLightBridge.isEncounterFleet(fleet)) {
                    continue;
                }
                consumer.accept(fleet);
            }
        });
    }

    private static boolean isCoopMirror(CampaignFleetAPI fleet) {
        return isPlayerMirror(fleet) || hasTag(fleet, NPC_MIRROR_TAG);
    }

    private static boolean isPlayerMirror(CampaignFleetAPI fleet) {
        MemoryAPI memory = fleet.getMemoryWithoutUpdate();
        return memory != null && memory.getBoolean(PLAYER_MIRROR_TAG);
    }

    private static boolean hasTag(CampaignFleetAPI fleet, String key) {
        MemoryAPI memory = fleet.getMemoryWithoutUpdate();
        return memory != null && memory.contains(key);
    }

    private static String factionId(CampaignFleetAPI fleet) {
        try {
            if (fleet.getFaction() != null) {
                return fleet.getFaction().getId();
            }
        } catch (RuntimeException ignored) {
            // fall through
        }
        return "";
    }

    private static boolean transponderOn(CampaignFleetAPI fleet) {
        try {
            return fleet.isTransponderOn();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private SectorAPI sectorOrNull() {
        try {
            return Global.getSector();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }
}
