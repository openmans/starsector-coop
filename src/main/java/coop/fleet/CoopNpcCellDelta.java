package coop.fleet;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * P3 transport, host side: decides whether an {@code NPC_FLEET_SET} tick goes out as the whole cell
 * or as an <b>increment</b>, and builds the frame either way.
 *
 * <p>{@link CoopNpcCellSnapshot} is the model this walks: the previous send is frozen as a snapshot
 * (cell key + sorted ids) and {@link CoopNpcCellSnapshot#diff} answers which ids arrived and which
 * left. That is only half of "what has to be re-sent", though, because a fleet whose id did not move
 * can still have changed — a transponder toggle, a roster edit, a rename, a repair all ride this same
 * frame and none of them changes the id set. So the base also keeps one
 * {@link CoopNpcFleetSetSnapshot#contentRecord} per fleet, which is exactly the union of the fields
 * the two send triggers fold in. A fleet whose content moved is carried in the increment with its new
 * body, the same way an arrival is; a fleet that neither arrived nor moved is not carried at all, and
 * the receiver leaves it alone.
 *
 * <h2>When it is not an increment</h2>
 * The increment is an optimisation, never the only way a receiver learns the truth, so every case it
 * cannot describe falls back to the whole set and says why in one line:
 * <ul>
 *   <li>{@link #REASON_PEER} — the peer has not completed this build's handshake. The handshake
 *       refuses a build mismatch, so this is the one gate that guarantees an increment is only ever
 *       addressed to a decoder that knows the delta group. A shorter frame is still a valid frame for
 *       an older decoder, but a <em>misleading</em> one: it would read the arrivals as the whole cell
 *       and dispose every fleet the increment did not carry.</li>
 *   <li>{@link #REASON_FIRST} — nothing has been sent for this cell yet (a fresh session, a resume,
 *       or a forced resend that dropped the base on purpose).</li>
 *   <li>{@link #REASON_DIVERGED} — the remembered base does not verify against its own cell key and
 *       ids. A base that lies must not be diffed against.</li>
 *   <li>{@link #REASON_CELL} — the frame now speaks for a different cell (a player jumped, or the
 *       scope went read/unreadable). Arrivals and departures across a cell boundary change what the
 *       frame is authoritative <em>for</em>, which is not a diff of one cell's contents.</li>
 *   <li>{@link #REASON_RESYNC} — {@link #FULL_RESYNC_INTERVAL_MILLIS} since the last whole set. A
 *       lost frame, a receiver that joined late and a receiver that misread an increment all heal on
 *       this floor; incremental delivery must never be the only way back.</li>
 *   <li>{@link #REASON_NOTHING} — a trigger fired but no fleet's content moved (possible when a hash
 *       moves for a reason this projection deliberately ignores). Nothing to say, so say everything.</li>
 *   <li>{@link #REASON_LARGER} — the increment would not be smaller. Measured, not estimated: both
 *       bodies exist by then, and the tie goes to the whole set.</li>
 * </ul>
 *
 * <p>Pure model: no engine types, no clock of its own, no I/O. The replicator owns the base and the
 * two timestamps; this class only compares them.
 */
public final class CoopNpcCellDelta {

    /** The peer has not completed this build's handshake; send the shape every build understands. */
    public static final String REASON_PEER = "peer";
    /** Nothing has been sent for this cell yet. */
    public static final String REASON_FIRST = "first";
    /** The remembered base does not verify against its own cell key and ids. */
    public static final String REASON_DIVERGED = "diverged";
    /** The frame now speaks for a different cell. */
    public static final String REASON_CELL = "cell-change";
    /** The periodic whole-set floor; see {@link #FULL_RESYNC_INTERVAL_MILLIS}. */
    public static final String REASON_RESYNC = "resync-floor";
    /** A trigger fired but nothing in the content projection moved. */
    public static final String REASON_NOTHING = "nothing-to-diff";
    /** The increment would not have been smaller than the whole set. */
    public static final String REASON_LARGER = "larger";
    /** The frame is an increment. */
    public static final String REASON_DELTA = "delta";

    /**
     * How long a cell may go without a whole set while increments are smaller. The floor exists
     * because the increment is not self-correcting on its own: a frame lost in the TCP backlog, a
     * guest that joined between two increments, or a receiver that dropped one would leave mirrors
     * wrong until an unrelated whole set happened to arrive. Thirty seconds is cheaper than the 1 Hz
     * full sets it replaces by more than an order of magnitude — even in a cell that churns every
     * tick, half a minute becomes a few increments plus one whole set instead of thirty whole sets.
     */
    public static final long FULL_RESYNC_INTERVAL_MILLIS = 30_000L;

    /** The unscoped frame's cell key: one cell that holds the whole world. */
    static final String WORLD_CELL = "world";

    private CoopNpcCellDelta() {
    }

    /**
     * What the receiver's copy of a cell looked like after a frame went out: the cell key, the
     * {@link CoopNpcCellSnapshot} content address of its id set, and one content record per fleet that
     * was sent.
     *
     * @param cellKey the cell that frame spoke for ({@link #cellKey(Set)})
     * @param hash    the cell snapshot's {@code hash()} at the moment of the send
     * @param records fleet id to content record, as sent
     */
    public record Base(String cellKey, String hash, Map<String, String> records) {

        public Base {
            Objects.requireNonNull(cellKey, "cellKey");
            hash = hash == null ? "" : hash;
            records = records == null ? Map.of() : java.util.Collections.unmodifiableMap(
                    new LinkedHashMap<>(records));
        }

        /** The ids of the fleets this base says the receiver holds. */
        public Set<String> ids() {
            return records.keySet();
        }
    }

    /**
     * One tick's decision, with the frame already built.
     *
     * @param frame   the {@code NPC_FLEET_SET} to send
     * @param delta   whether {@code frame} is an increment
     * @param reason  {@link #REASON_DELTA} or the fallback that produced the whole set
     * @param body    {@code frame.encode()}, built once so the size comparison and the send share it
     * @param added   ids the base did not hold at all; zero for a whole set
     * @param changed ids the base held with different content; zero for a whole set
     */
    public record Plan(CoopNpcFleetSetSnapshot frame, boolean delta, String reason, String body,
                       int added, int changed) {

        public Plan {
            Objects.requireNonNull(frame, "frame");
            Objects.requireNonNull(reason, "reason");
            body = body == null ? "" : body;
        }

        /** Ids the receiver must drop; empty for a whole set. */
        public List<String> removed() {
            return frame.hasDelta() ? frame.delta().removed() : List.of();
        }

        /** Ids the frame carries a body for. */
        public List<String> carried() {
            List<String> ids = new ArrayList<>(frame.fleets().size());
            for (CoopNpcFleetSnapshot fleet : frame.fleets()) {
                ids.add(fleet.coopFleetId());
            }
            return ids;
        }
    }

    /**
     * The cell a frame speaks for: its sorted scope ids, or {@link #WORLD_CELL} for an unscoped frame.
     * The scope is already canonical (sorted, de-duplicated) where it is built, so two frames naming
     * the same cells agree here no matter what order the caller's set held.
     */
    public static String cellKey(Set<String> scope) {
        if (scope == null || scope.isEmpty()) {
            return WORLD_CELL;
        }
        List<String> ids = new ArrayList<>(scope);
        ids.removeIf(id -> id == null || id.isEmpty());
        if (ids.isEmpty()) {
            return WORLD_CELL;
        }
        ids.sort(null);
        return String.join(",", ids);
    }

    /**
     * The base a receiver holds once {@code sent} has been applied: the ids as a cell snapshot, plus
     * the content record of every fleet in it.
     */
    public static Base base(String cellKey, List<CoopNpcFleetSnapshot> sent) {
        List<CoopNpcFleetSnapshot> fleets = sent == null ? List.of() : sent;
        Map<String, String> records = new LinkedHashMap<>(Math.max(4, fleets.size() * 2));
        List<String> ids = new ArrayList<>(fleets.size());
        for (CoopNpcFleetSnapshot fleet : fleets) {
            ids.add(fleet.coopFleetId());
            records.put(fleet.coopFleetId(), CoopNpcFleetSetSnapshot.contentRecord(fleet));
        }
        String hash = CoopNpcCellSnapshot.build(cellKey, 0L, null, ids).hash();
        return new Base(cellKey, hash, records);
    }

    /**
     * Decides this tick's frame.
     *
     * @param previous            the base the receiver holds, or null when nothing was sent
     * @param fleets              the whole cell as captured this tick
     * @param scope               the frame's cells, null/empty for the whole world
     * @param peerReady           whether the peer completed this build's handshake
     * @param nowMillis           the tick's wall clock
     * @param lastFullSetAtMillis when the last whole set went out (a tick with no send leaves it alone)
     * @return the frame to send, and why it is the shape it is
     */
    public static Plan plan(Base previous, List<CoopNpcFleetSnapshot> fleets, Set<String> scope,
                            boolean peerReady, long nowMillis, long lastFullSetAtMillis) {
        List<CoopNpcFleetSnapshot> current = fleets == null ? List.of() : fleets;
        String cellKey = cellKey(scope);
        CoopNpcFleetSetSnapshot full = CoopNpcFleetSetSnapshot.create(current, scope);
        // Built once: it is the fallback body, and it is the yardstick the increment is measured
        // against. Encoding is far cheaper than the frame it produces, and every earlier wave paid it
        // on every send anyway.
        String fullBody = full.encode();

        String fallback = fallback(previous, cellKey, peerReady, nowMillis, lastFullSetAtMillis);
        if (fallback != null) {
            return new Plan(full, false, fallback, fullBody, 0, 0);
        }

        CoopNpcCellSnapshot.Snapshot from = CoopNpcCellSnapshot.build(cellKey, 0L, null,
                new ArrayList<>(previous.ids()));
        CoopNpcCellSnapshot.Snapshot to = CoopNpcCellSnapshot.build(cellKey, 0L, null, idsOf(current));
        CoopNpcCellSnapshot.Diff diff = CoopNpcCellSnapshot.diff(from, to);

        Map<String, String> now = contentOf(current);
        int added = diff.added().size();
        Set<String> carriedIds = new HashSet<>(diff.added());
        for (Map.Entry<String, String> entry : now.entrySet()) {
            String was = previous.records().get(entry.getKey());
            if (was != null && !was.equals(entry.getValue())) {
                carriedIds.add(entry.getKey());
            }
        }
        int changed = carriedIds.size() - added;
        if (carriedIds.isEmpty() && diff.removed().isEmpty()) {
            return new Plan(full, false, REASON_NOTHING, fullBody, 0, 0);
        }

        List<CoopNpcFleetSnapshot> carried = new ArrayList<>(carriedIds.size());
        for (CoopNpcFleetSnapshot fleet : current) {
            if (carriedIds.contains(fleet.coopFleetId())) {
                carried.add(fleet);
            }
        }
        CoopNpcFleetSetSnapshot increment = new CoopNpcFleetSetSnapshot(carried, full.setHash(), scope,
                new CoopNpcFleetSetSnapshot.Delta(previous.hash(), diff.removed()));
        String incrementBody = increment.encode();
        if (incrementBody.length() >= fullBody.length()) {
            // A tie goes to the whole set: it is the shape that needs no base on the other side.
            return new Plan(full, false, REASON_LARGER, fullBody, 0, 0);
        }
        return new Plan(increment, true, REASON_DELTA, incrementBody, added, changed);
    }

    /** The reason this tick cannot be an increment, or null when it can. */
    private static String fallback(Base previous, String cellKey, boolean peerReady, long nowMillis,
                                   long lastFullSetAtMillis) {
        if (!peerReady) {
            return REASON_PEER;
        }
        if (previous == null) {
            return REASON_FIRST;
        }
        if (!previous.cellKey().equals(cellKey)) {
            return REASON_CELL;
        }
        if (!previous.hash().equals(cellHash(previous))) {
            return REASON_DIVERGED;
        }
        if (nowMillis - lastFullSetAtMillis >= FULL_RESYNC_INTERVAL_MILLIS) {
            return REASON_RESYNC;
        }
        return null;
    }

    /** The content address the base claims, recomputed from the ids it says it holds. */
    private static String cellHash(Base base) {
        return CoopNpcCellSnapshot.build(base.cellKey(), 0L, null,
                new ArrayList<>(base.ids())).hash();
    }

    private static List<String> idsOf(List<CoopNpcFleetSnapshot> fleets) {
        List<String> ids = new ArrayList<>(fleets.size());
        for (CoopNpcFleetSnapshot fleet : fleets) {
            ids.add(fleet.coopFleetId());
        }
        return ids;
    }

    private static Map<String, String> contentOf(List<CoopNpcFleetSnapshot> fleets) {
        Map<String, String> records = new HashMap<>(Math.max(4, fleets.size() * 2));
        for (CoopNpcFleetSnapshot fleet : fleets) {
            records.put(fleet.coopFleetId(), CoopNpcFleetSetSnapshot.contentRecord(fleet));
        }
        return records;
    }
}
