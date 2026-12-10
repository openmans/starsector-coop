package coop.fleet;

import coop.cell.CellVersion;
import coop.handshake.CoopChecksum;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;

/**
 * P3 transport: one cell's NPC fleet set, frozen as a versioned snapshot that can ride the R13 cell
 * version layer instead of a bare full set.
 *
 * <p>A {@link Snapshot} is the pure, engine-free value the host would offer to
 * {@link coop.cell.CellStore#accept}: the cell key, the sequence number and {@link CellVersion} base
 * it was built from, and the cell's fleet ids in canonical (sorted, de-duplicated) order. It is built
 * from plain strings, so nothing here reads a {@code CampaignFleetAPI}, reflects over an engine
 * object, or touches the game clock. Whether the snapshot may be written is deliberately not decided
 * here — the store arbitrates leases, bases and sequence order, and a snapshot built on a stale or
 * missing base comes back as {@link coop.cell.CellWriteResult#CONFLICT} exactly like any other
 * write.
 *
 * <p>{@link Snapshot#hash()} is the snapshot's content address: a SHA-256 over the cell key and the
 * sorted ids, with each id length-prefixed so two different id lists can never encode to the same
 * text (a fleet id is not assumed to be free of separators). Sequence number and base are provenance,
 * not content: the same fleet set written again at a higher sequence keeps the same hash, which is
 * what lets the R13 layer answer "the state did not change, only the stamp" without re-sending
 * anything. The hash depends on nothing outside this process — the same id set hashes identically on
 * host and guest.
 *
 * <p>{@link #diff} turns two snapshots of the same cell into the added/removed id lists a delta send
 * can carry; applying it to a receiver's copy of {@code from} reconstructs {@code to} exactly, so a
 * delta is only ever as large as the churn, not as large as the set. Ids present in both snapshots are
 * absent from the diff by construction. A later wave owns the wire format and the pump wiring; this
 * class is only the model those steps share.
 *
 * <p>Column rule (2026-09-13 family): a fleet set is a set, so input order must never leak into a
 * hash, a delta, or a log line — every list handed out here is sorted and immutable.
 */
public final class CoopNpcCellSnapshot {

    /** Bumped if the canonical hash encoding ever changes, so old and new hashes cannot collide. */
    private static final String HASH_DOMAIN = "coop.npc.cellFleetSet/1";

    private CoopNpcCellSnapshot() {
    }

    /**
     * A cell's NPC fleet set at one point in the version history.
     *
     * @param cellKey  the R13 cell the set belongs to (a whole system, or a hyperspace cell)
     * @param seq      the writer's sequence number for the write this snapshot is meant to be
     * @param base     the cell version the snapshot was built from, or null for a first write
     * @param fleetIds the cell's fleet ids, canonical: sorted, de-duplicated, no null/blank entries
     */
    public record Snapshot(String cellKey, long seq, CellVersion base, List<String> fleetIds) {

        public Snapshot {
            Objects.requireNonNull(cellKey, "cellKey");
            if (cellKey.isBlank()) {
                throw new IllegalArgumentException("cellKey must not be blank");
            }
            if (seq < 0L) {
                throw new IllegalArgumentException("seq must not be negative: " + seq);
            }
            fleetIds = canonicalIds(fleetIds);
        }

        /**
         * The stable content hash described in the class comment. Equal fleet sets produce equal
         * hashes regardless of input order, duplicates, or sequence number; a different cell or a
         * different id produces a different hash.
         */
        public String hash() {
            StringBuilder canonical = new StringBuilder(HASH_DOMAIN).append('\n').append(cellKey);
            for (String fleetId : fleetIds) {
                // Length-prefixed so ["ab", "c"] and ["a", "bc"] cannot collide.
                canonical.append('\n').append(fleetId.length()).append(':').append(fleetId);
            }
            return CoopChecksum.sha256Text(canonical.toString());
        }

        /** Whether the cell currently has no fleets. */
        public boolean isEmpty() {
            return fleetIds.isEmpty();
        }

        /**
         * The version this snapshot becomes once {@code writerId} writes it from {@link #base}. The
         * store builds the same stamp on {@code accept}; this lets the caller show, test or log it
         * without a write.
         */
        public CellVersion version(String writerId) {
            return new CellVersion(writerId, seq, base);
        }
    }

    /**
     * The churn between two snapshots: ids to add and ids to remove, both sorted. Applying
     * {@code removed} then {@code added} to {@code from}'s set yields {@code to}'s set.
     */
    public record Diff(List<String> added, List<String> removed) {

        public Diff {
            added = sortedCopy(added, "added");
            removed = sortedCopy(removed, "removed");
        }

        /** Whether nothing changed. */
        public boolean isEmpty() {
            return added.isEmpty() && removed.isEmpty();
        }
    }

    /**
     * Freeze a cell's fleet ids into a snapshot.
     *
     * @param cellKey  the cell the set belongs to; must not be blank
     * @param seq      the sequence number the caller will offer with it; must be non-negative
     * @param base     the version the caller built it from, or null for a first write
     * @param fleetIds the cell's fleet ids in any order; null is the empty set, null/blank entries
     *                 are dropped, duplicates collapse
     * @return the canonical snapshot
     */
    public static Snapshot build(String cellKey, long seq, CellVersion base, List<String> fleetIds) {
        return new Snapshot(cellKey, seq, base, fleetIds);
    }

    /**
     * The delta from one snapshot to another of the same cell.
     *
     * @param from the receiver's known snapshot
     * @param to   the sender's current snapshot
     * @return the ids {@code to} adds and the ids it drops, both sorted
     * @throws IllegalArgumentException if the snapshots name different cells; a delta is only
     *                                  meaningful within one cell's history
     */
    public static Diff diff(Snapshot from, Snapshot to) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        if (!from.cellKey().equals(to.cellKey())) {
            throw new IllegalArgumentException(
                    "cannot diff snapshots of different cells: " + from.cellKey() + " vs " + to.cellKey());
        }

        List<String> added = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        List<String> left = from.fleetIds();
        List<String> right = to.fleetIds();
        int i = 0;
        int j = 0;
        while (i < left.size() && j < right.size()) {
            int order = left.get(i).compareTo(right.get(j));
            if (order == 0) {
                i++;
                j++;
            } else if (order < 0) {
                removed.add(left.get(i++));
            } else {
                added.add(right.get(j++));
            }
        }
        while (i < left.size()) {
            removed.add(left.get(i++));
        }
        while (j < right.size()) {
            added.add(right.get(j++));
        }
        return new Diff(added, removed);
    }

    /** Sorted, de-duplicated, immutable; null input is the empty set. */
    private static List<String> canonicalIds(List<String> fleetIds) {
        if (fleetIds == null || fleetIds.isEmpty()) {
            return List.of();
        }
        TreeSet<String> sorted = new TreeSet<>();
        for (String fleetId : fleetIds) {
            if (fleetId != null && !fleetId.isBlank()) {
                sorted.add(fleetId);
            }
        }
        return sorted.isEmpty() ? List.of() : List.copyOf(sorted);
    }

    private static List<String> sortedCopy(List<String> ids, String name) {
        Objects.requireNonNull(ids, name);
        List<String> copy = new ArrayList<>(ids);
        copy.sort(null);
        return List.copyOf(copy);
    }
}
