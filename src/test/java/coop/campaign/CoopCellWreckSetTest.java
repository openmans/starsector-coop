package coop.campaign;

import coop.cell.CellVersion;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3 transport part B: the wreck/salvage set as versioned cells.
 *
 * <p>Four properties are pinned here: tombstones are monotone (a removed wreck never reappears),
 * the snapshot hash is stable, cells are isolated from each other, and memory is bounded with the
 * documented eviction policy.
 */
class CoopCellWreckSetTest {

    private static final String CELL_A = "SYSTEM:jangala";
    private static final String CELL_B = "SYSTEM:corvus";

    private final CoopCellWreckSet set = new CoopCellWreckSet();

    // ---- membership --------------------------------------------------------------------------

    @Test
    void addPlacesTheWreckInTheCellAndContainsFindsIt() {
        assertTrue(set.add(CELL_A, "wreck:a"));

        assertTrue(set.contains("wreck:a"));
        assertEquals(1, set.size());
        assertEquals(List.of(CELL_A), set.cells());
    }

    @Test
    void theSingleArgumentAddUsesTheHyperspaceCell() {
        assertTrue(set.add("wreck:h"));

        assertEquals(List.of(CoopCellWreckSet.HYPERSPACE_CELL), set.cells());
        assertEquals(List.of("wreck:h"),
                set.snapshot(CoopCellWreckSet.HYPERSPACE_CELL, 0L, null).ids());
    }

    @Test
    void addingTheSameWreckToTheSameCellAgainIsANoOp() {
        assertTrue(set.add(CELL_A, "wreck:a"));

        assertFalse(set.add(CELL_A, "wreck:a"));
        assertEquals(1, set.size());
    }

    @Test
    void aWreckBelongsToExactlyOneCell() {
        set.add(CELL_A, "wreck:a");

        assertThrows(IllegalArgumentException.class, () -> set.add(CELL_B, "wreck:a"));
        assertEquals(List.of("wreck:a"), set.snapshot(CELL_A, 0L, null).ids());
        assertTrue(set.snapshot(CELL_B, 0L, null).ids().isEmpty());
    }

    @Test
    void blankIdsAndCellsAreProgrammingErrors() {
        assertThrows(IllegalArgumentException.class, () -> set.add(" "));
        assertThrows(IllegalArgumentException.class, () -> set.add(CELL_A, " "));
        assertThrows(IllegalArgumentException.class, () -> set.add(" ", "wreck:a"));
        assertThrows(IllegalArgumentException.class, () -> set.contains(" "));
        assertThrows(IllegalArgumentException.class, () -> set.remove(" "));
        assertThrows(IllegalArgumentException.class, () -> set.tombstone(" "));
        assertThrows(IllegalArgumentException.class, () -> set.snapshot(" ", 0L, null));
        assertThrows(NullPointerException.class, () -> set.add(null));
    }

    // ---- monotone tombstones -----------------------------------------------------------------

    @Test
    void aTombstonedWreckNeverReappears() {
        set.add(CELL_A, "wreck:a");

        assertTrue(set.tombstone("wreck:a"));
        assertFalse(set.contains("wreck:a"));

        assertFalse(set.add(CELL_A, "wreck:a"));
        assertFalse(set.add(CELL_B, "wreck:a"));
        assertFalse(set.add("wreck:a"));
        assertFalse(set.contains("wreck:a"));
        assertTrue(set.snapshot(CELL_A, 0L, null).ids().isEmpty());
    }

    @Test
    void removingAWreckTombstonesItSoAnAddCannotResurrectIt() {
        set.add(CELL_A, "wreck:a");

        assertTrue(set.remove("wreck:a"));
        assertTrue(set.isTombstoned("wreck:a"));
        assertFalse(set.add(CELL_A, "wreck:a"));
        assertTrue(set.snapshot(CELL_A, 0L, null).ids().isEmpty());
    }

    @Test
    void removingAnUnknownWreckStillRecordsTheTombstone() {
        assertFalse(set.remove("wreck:ghost"));

        assertTrue(set.isTombstoned("wreck:ghost"));
        assertFalse(set.add(CELL_A, "wreck:ghost"));
        assertEquals(0, set.size());
    }

    @Test
    void tombstoningTwiceIsIdempotent() {
        assertTrue(set.tombstone("wreck:a"));
        assertFalse(set.tombstone("wreck:a"));

        assertEquals(1, set.tombstoneCount());
    }

    @Test
    void aTombstoneIsGlobalAcrossCells() {
        set.add(CELL_A, "wreck:a");
        set.add(CELL_B, "wreck:b");

        set.tombstone("wreck:a");

        assertFalse(set.contains("wreck:a"));
        assertFalse(set.add(CELL_B, "wreck:a"));
        assertEquals(List.of("wreck:b"), set.snapshot(CELL_B, 0L, null).ids());
        assertTrue(set.snapshot(CELL_A, 0L, null).ids().isEmpty());
    }

    // ---- hash stability ----------------------------------------------------------------------

    @Test
    void theSnapshotOrdersIdsAndHashesIdenticallyRegardlessOfInsertionOrder() {
        CoopCellWreckSet first = new CoopCellWreckSet();
        first.add(CELL_A, "wreck:c");
        first.add(CELL_A, "wreck:a");
        first.add(CELL_A, "wreck:b");

        CoopCellWreckSet second = new CoopCellWreckSet();
        second.add(CELL_A, "wreck:a");
        second.add(CELL_A, "wreck:b");
        second.add(CELL_A, "wreck:c");

        CoopCellWreckSet.Snapshot one = first.snapshot(CELL_A, 0L, null);
        CoopCellWreckSet.Snapshot two = second.snapshot(CELL_A, 0L, null);

        assertEquals(List.of("wreck:a", "wreck:b", "wreck:c"), one.ids());
        assertEquals(one.ids(), two.ids());
        assertEquals(one.hash(), two.hash());
    }

    @Test
    void theHashIsContentStableAcrossVersionAdvances() {
        set.add(CELL_A, "wreck:a");

        CoopCellWreckSet.Snapshot first = set.snapshot(CELL_A, 0L, null);
        CellVersion base = new CellVersion("host", 0L, null);
        CoopCellWreckSet.Snapshot second = set.snapshot(CELL_A, 1L, base);

        assertEquals(first.hash(), second.hash());
        assertEquals(first.ids(), second.ids());
        assertNotEquals(first.seq(), second.seq());
    }

    @Test
    void theHashChangesWhenTheContentChanges() {
        set.add(CELL_A, "wreck:a");
        String before = set.snapshot(CELL_A, 0L, null).hash();

        set.add(CELL_A, "wreck:b");
        String added = set.snapshot(CELL_A, 1L, null).hash();
        set.remove("wreck:b");
        String removed = set.snapshot(CELL_A, 2L, null).hash();

        assertNotEquals(before, added);
        assertNotEquals(added, removed);
        assertEquals(before, removed);
    }

    @Test
    void theHashIsScopedToTheCell() {
        // One wreck belongs to one cell, so "the same id set in two cells" is modelled by two sets:
        // a receiver comparing hashes across cells must not be able to confuse their contents.
        CoopCellWreckSet first = new CoopCellWreckSet();
        first.add(CELL_A, "wreck:a");
        CoopCellWreckSet second = new CoopCellWreckSet();
        second.add(CELL_B, "wreck:a");

        CoopCellWreckSet.Snapshot a = first.snapshot(CELL_A, 0L, null);
        CoopCellWreckSet.Snapshot b = second.snapshot(CELL_B, 0L, null);

        assertEquals(a.ids(), b.ids());
        assertNotEquals(a.hash(), b.hash());
    }

    @Test
    void theHashIsASha256HexDigest() {
        set.add(CELL_A, "wreck:a");

        assertTrue(set.snapshot(CELL_A, 0L, null).hash().matches("[0-9a-f]{64}"));
    }

    @Test
    void anEmptyCellStillHasAStableHash() {
        CoopCellWreckSet.Snapshot one = set.snapshot("SYSTEM:nowhere", 0L, null);
        CoopCellWreckSet.Snapshot two = set.snapshot("SYSTEM:nowhere", 0L, null);

        assertTrue(one.ids().isEmpty());
        assertEquals(one.hash(), two.hash());
        assertEquals(64, one.hash().length());
    }

    // ---- cell isolation ----------------------------------------------------------------------

    @Test
    void snapshotsOnlyCarryTheWrecksOfTheirOwnCell() {
        set.add(CELL_A, "wreck:a1");
        set.add(CELL_A, "wreck:a2");
        set.add(CELL_B, "wreck:b1");
        set.add("wreck:h");

        assertEquals(List.of("wreck:a1", "wreck:a2"), set.snapshot(CELL_A, 0L, null).ids());
        assertEquals(List.of("wreck:b1"), set.snapshot(CELL_B, 0L, null).ids());
        assertEquals(List.of("wreck:h"),
                set.snapshot(CoopCellWreckSet.HYPERSPACE_CELL, 0L, null).ids());
        assertEquals(4, set.size());
    }

    @Test
    void cellsAreListedInSortedOrder() {
        set.add(CELL_B, "wreck:b");
        set.add(CoopCellWreckSet.HYPERSPACE_CELL, "wreck:h");
        set.add(CELL_A, "wreck:a");

        assertEquals(List.of(CoopCellWreckSet.HYPERSPACE_CELL, CELL_B, CELL_A), set.cells());
    }

    @Test
    void emptyingACellLeavesItAddressableInSnapshotsAndTheCellList() {
        set.add(CELL_A, "wreck:a");
        set.remove("wreck:a");

        assertEquals(List.of(CELL_A), set.cells());
        assertTrue(set.snapshot(CELL_A, 0L, null).ids().isEmpty());
    }

    @Test
    void removingOneCellsWreckDoesNotDisturbItsNeighbour() {
        set.add(CELL_A, "wreck:a");
        set.add(CELL_B, "wreck:b");
        String hashB = set.snapshot(CELL_B, 0L, null).hash();

        set.remove("wreck:a");

        assertTrue(set.contains("wreck:b"));
        assertEquals(hashB, set.snapshot(CELL_B, 0L, null).hash());
        assertFalse(set.contains("wreck:a"));
    }

    // ---- versioned cell ----------------------------------------------------------------------

    @Test
    void snapshotsMustNotMoveACellVersionBackwards() {
        set.add(CELL_A, "wreck:a");
        CoopCellWreckSet.Snapshot first = set.snapshot(CELL_A, 0L, null);
        assertNull(first.base());

        CellVersion base = new CellVersion("host", 0L, null);
        CoopCellWreckSet.Snapshot second = set.snapshot(CELL_A, 1L, base);
        assertEquals(base, second.base());

        // The same sequence number is an idempotent re-snapshot, not a new version.
        assertEquals(second, set.snapshot(CELL_A, 1L, base));

        // Moving the version backwards is refused.
        assertThrows(IllegalStateException.class, () -> set.snapshot(CELL_A, 0L, null));

        // A base that does not predate the snapshot is nonsense.
        assertThrows(IllegalArgumentException.class,
                () -> set.snapshot(CELL_A, 2L, new CellVersion("host", 2L, base)));

        // Negative sequence numbers are rejected outright.
        assertThrows(IllegalArgumentException.class, () -> set.snapshot(CELL_A, -1L, null));
    }

    @Test
    void versionsAreTrackedPerCell() {
        set.add(CELL_A, "wreck:a");
        set.add(CELL_B, "wreck:b");

        set.snapshot(CELL_A, 5L, null);
        // CELL_B has never been snapshotted, so its first snapshot may still use a low seq.
        assertEquals(1L, set.snapshot(CELL_B, 1L, null).seq());
        assertThrows(IllegalStateException.class, () -> set.snapshot(CELL_A, 4L, null));
    }

    @Test
    void liveIdsReadsASortedCellWithoutAdvancingItsSnapshotVersion() {
        set.add(CELL_A, "wreck:c");
        set.add(CELL_A, "wreck:a");
        set.add(CELL_B, "wreck:b");

        assertEquals(List.of("wreck:a", "wreck:c"), set.liveIds(CELL_A));
        assertEquals(List.of("wreck:b"), set.liveIds(CELL_B));
        assertTrue(set.liveIds("SYSTEM:nowhere").isEmpty());

        // The read must not burn a version: the cell's first snapshot may still use seq 0.
        assertEquals(0L, set.snapshot(CELL_A, 0L, null).seq());
    }

    @Test
    void aTombstonedWreckLeavesTheLiveIdsOfEveryCell() {
        set.add(CELL_A, "wreck:a");
        set.add(CELL_B, "wreck:b");

        set.tombstone("wreck:a");

        assertTrue(set.liveIds(CELL_A).isEmpty());
        assertEquals(List.of("wreck:b"), set.liveIds(CELL_B));
        assertEquals(1, set.size());
    }

    // ---- bounded memory ----------------------------------------------------------------------

    @Test
    void theLiveSetIsCappedAndRefusesSilentEviction() {
        for (int i = 0; i < CoopCellWreckSet.MAX_WRECKS; i++) {
            assertTrue(set.add(CELL_A, "wreck:live-" + i));
        }

        assertThrows(IllegalStateException.class,
                () -> set.add(CELL_A, "wreck:live-overflow"));
        assertFalse(set.contains("wreck:live-overflow"));
        assertEquals(CoopCellWreckSet.MAX_WRECKS, set.size());
    }

    @Test
    void tombstonesEvictTheOldestOnceTheCapIsReached() {
        int over = CoopCellWreckSet.MAX_TOMBSTONES + 1;
        for (int i = 0; i < over; i++) {
            set.remove("wreck:old-" + i);
        }

        assertEquals(CoopCellWreckSet.MAX_TOMBSTONES, set.tombstoneCount());
        // FIFO: the first tombstone ever recorded is the one that fell off ...
        assertFalse(set.isTombstoned("wreck:old-0"));
        // ... while the most recent deletions are still guarded.
        assertTrue(set.isTombstoned("wreck:old-" + (over - 1)));
        assertTrue(set.isTombstoned("wreck:old-" + (over - 2)));
    }

    @Test
    void anEvictedTombstoneIsTheOnlyWayARemovedWreckCanBeAddedAgain() {
        int over = CoopCellWreckSet.MAX_TOMBSTONES + 1;
        for (int i = 0; i < over; i++) {
            set.remove("wreck:old-" + i);
        }

        // Documented policy: monotonicity is guaranteed for every retained tombstone; only the
        // oldest id, whose removal is older than MAX_TOMBSTONES later removals, loses its guard.
        assertTrue(set.add(CELL_A, "wreck:old-0"));
        assertFalse(set.add(CELL_A, "wreck:old-" + (over - 1)));
    }

    // ---- lifecycle ---------------------------------------------------------------------------

    @Test
    void resetForgetsCellsTombstonesAndVersions() {
        set.add(CELL_A, "wreck:a");
        set.tombstone("wreck:b");
        set.snapshot(CELL_A, 3L, null);

        set.reset();

        assertEquals(0, set.size());
        assertEquals(0, set.tombstoneCount());
        assertTrue(set.cells().isEmpty());
        assertFalse(set.isTombstoned("wreck:b"));
        assertTrue(set.add(CELL_A, "wreck:a"));
        // The version chain restarts with the reset.
        assertEquals(0L, set.snapshot(CELL_A, 0L, null).seq());
    }
}
