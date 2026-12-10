package coop.fleet;

import coop.cell.CellLeaseRegistry;
import coop.cell.CellStore;
import coop.cell.CellVersion;
import coop.cell.CellWriteResult;
import coop.cell.CoopWriterRank;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The R13 cell snapshot planner: a cell's fleet id set becomes a versioned, canonically hashed
 * snapshot, and two snapshots reduce to the add/remove delta a send can carry instead of the full
 * set.
 */
class CoopNpcCellSnapshotTest {

    private static final String CELL = "SYSTEM:jangala";
    private static final String OTHER_CELL = "SYSTEM:corvus";
    private static final String WRITER = "host";

    @Test
    void theHashIsIndependentOfIdOrderAndDuplicates() {
        CoopNpcCellSnapshot.Snapshot ascending = CoopNpcCellSnapshot.build(
                CELL, 7L, null, List.of("alpha", "beta", "gamma"));
        CoopNpcCellSnapshot.Snapshot shuffled = CoopNpcCellSnapshot.build(
                CELL, 7L, null, List.of("gamma", "alpha", "beta", "alpha"));

        assertEquals(List.of("alpha", "beta", "gamma"), shuffled.fleetIds());
        assertEquals(ascending.fleetIds(), shuffled.fleetIds());
        assertEquals(ascending.hash(), shuffled.hash());
        assertEquals(ascending, shuffled);
    }

    @Test
    void theSameIdsAlwaysProduceTheSameHash() {
        List<String> ids = List.of("f1", "f2", "f3");

        String first = CoopNpcCellSnapshot.build(CELL, 1L, null, ids).hash();
        String second = CoopNpcCellSnapshot.build(CELL, 2L, null, ids).hash();

        // The seq is provenance, not content: the same state written later keeps its state hash.
        assertEquals(first, second);
        assertNotEquals(first, CoopNpcCellSnapshot.build(CELL, 2L, null, List.of("f1", "f2")).hash());
        // The cell key is part of the content address, so equal id lists in two cells stay distinct.
        assertNotEquals(first,
                CoopNpcCellSnapshot.build(OTHER_CELL, 1L, null, ids).hash());
    }

    @Test
    void theBuildCopiesTheCallersList() {
        List<String> mutable = new ArrayList<>(List.of("bravo", "alpha"));
        CoopNpcCellSnapshot.Snapshot snapshot =
                CoopNpcCellSnapshot.build(CELL, 0L, null, mutable);

        mutable.add("zulu");

        assertEquals(List.of("alpha", "bravo"), snapshot.fleetIds());
    }

    @Test
    void anEmptySetIsAValidSnapshot() {
        CoopNpcCellSnapshot.Snapshot empty =
                CoopNpcCellSnapshot.build(CELL, 0L, null, List.of());
        CoopNpcCellSnapshot.Snapshot nullIds =
                CoopNpcCellSnapshot.build(CELL, 0L, null, null);

        assertEquals(List.of(), empty.fleetIds());
        assertTrue(empty.isEmpty());
        assertEquals(empty.hash(), nullIds.hash());
        assertTrue(CoopNpcCellSnapshot.diff(empty, nullIds).isEmpty());
        assertFalse(CoopNpcCellSnapshot.build(CELL, 0L, null, List.of("f1")).isEmpty());
    }

    @Test
    void theDiffReportsAddedAndRemovedIdsInSortedOrder() {
        CoopNpcCellSnapshot.Snapshot from = CoopNpcCellSnapshot.build(
                CELL, 1L, null, List.of("a", "c", "e"));
        CoopNpcCellSnapshot.Snapshot to = CoopNpcCellSnapshot.build(
                CELL, 2L, null, List.of("d", "b", "c"));

        CoopNpcCellSnapshot.Diff diff = CoopNpcCellSnapshot.diff(from, to);

        assertEquals(List.of("b", "d"), diff.added());
        assertEquals(List.of("a", "e"), diff.removed());
        assertFalse(diff.isEmpty());
    }

    @Test
    void identicalSetsProduceAnEmptyDiff() {
        CoopNpcCellSnapshot.Snapshot from = CoopNpcCellSnapshot.build(
                CELL, 1L, null, List.of("b", "a"));
        CoopNpcCellSnapshot.Snapshot to = CoopNpcCellSnapshot.build(
                CELL, 4L, null, List.of("a", "b"));

        assertTrue(CoopNpcCellSnapshot.diff(from, to).isEmpty());
    }

    @Test
    void anEmptySideDiffsToTheWholeOtherSide() {
        CoopNpcCellSnapshot.Snapshot empty =
                CoopNpcCellSnapshot.build(CELL, 0L, null, List.of());
        CoopNpcCellSnapshot.Snapshot full = CoopNpcCellSnapshot.build(
                CELL, 1L, null, List.of("f2", "f1"));

        assertEquals(List.of("f1", "f2"), CoopNpcCellSnapshot.diff(empty, full).added());
        assertEquals(List.of(), CoopNpcCellSnapshot.diff(empty, full).removed());
        assertEquals(List.of("f1", "f2"), CoopNpcCellSnapshot.diff(full, empty).removed());
        assertEquals(List.of(), CoopNpcCellSnapshot.diff(full, empty).added());
    }

    @Test
    void diffRefusesSnapshotsOfDifferentCells() {
        CoopNpcCellSnapshot.Snapshot here =
                CoopNpcCellSnapshot.build(CELL, 0L, null, List.of("f1"));
        CoopNpcCellSnapshot.Snapshot elsewhere =
                CoopNpcCellSnapshot.build(OTHER_CELL, 0L, null, List.of("f1"));

        assertThrows(IllegalArgumentException.class,
                () -> CoopNpcCellSnapshot.diff(here, elsewhere));
    }

    @Test
    void buildValidatesTheKeyAndSequence() {
        assertThrows(IllegalArgumentException.class,
                () -> CoopNpcCellSnapshot.build(" ", 0L, null, List.of("f1")));
        assertThrows(NullPointerException.class,
                () -> CoopNpcCellSnapshot.build(null, 0L, null, List.of("f1")));
        assertThrows(IllegalArgumentException.class,
                () -> CoopNpcCellSnapshot.build(CELL, -1L, null, List.of("f1")));
    }

    @Test
    void aSnapshotOnTheCurrentVersionIsAcceptedAndAdvancedByTheStore() {
        CellStore store = storeWithFakeLease();
        CellVersion firstBase = null;
        CoopNpcCellSnapshot.Snapshot first = CoopNpcCellSnapshot.build(
                CELL, 0L, firstBase, List.of("f2", "f1"));

        assertEquals(CellWriteResult.ACCEPTED, store.accept(CELL, WRITER,
                first.seq(), first.base(), first.hash(), 1_000L));
        assertEquals(first.version(WRITER), store.currentVersion(CELL));
        assertEquals(first.hash(), store.currentHash(CELL));

        CoopNpcCellSnapshot.Snapshot second = CoopNpcCellSnapshot.build(
                CELL, 1L, first.version(WRITER), List.of("f1", "f2", "f3"));
        assertEquals(CellWriteResult.ACCEPTED, store.accept(CELL, WRITER,
                second.seq(), second.base(), second.hash(), 1_000L));
        assertEquals(second.hash(), store.currentHash(CELL));
    }

    @Test
    void aSnapshotBuiltOnAStaleBaseIsAConflictTheStoreLeavesAlone() {
        CellStore store = storeWithFakeLease();
        CoopNpcCellSnapshot.Snapshot first = CoopNpcCellSnapshot.build(
                CELL, 0L, null, List.of("f1"));
        store.accept(CELL, WRITER, first.seq(), first.base(), first.hash(), 1_000L);
        CoopNpcCellSnapshot.Snapshot second = CoopNpcCellSnapshot.build(
                CELL, 1L, first.version(WRITER), List.of("f1", "f2"));
        store.accept(CELL, WRITER, second.seq(), second.base(), second.hash(), 1_000L);

        // A fork: grown from the first version while the cell already moved to the second.
        CoopNpcCellSnapshot.Snapshot fork = CoopNpcCellSnapshot.build(
                CELL, 2L, first.version(WRITER), List.of("f9"));

        assertEquals(CellWriteResult.CONFLICT, store.accept(CELL, WRITER,
                fork.seq(), fork.base(), fork.hash(), 1_000L));
        assertEquals(second.version(WRITER), store.currentVersion(CELL));
        assertEquals(second.hash(), store.currentHash(CELL));
    }

    @Test
    void aRootSnapshotCannotOverwriteAWrittenCell() {
        CellStore store = storeWithFakeLease();
        CoopNpcCellSnapshot.Snapshot first = CoopNpcCellSnapshot.build(
                CELL, 0L, null, List.of("f1"));
        store.accept(CELL, WRITER, first.seq(), first.base(), first.hash(), 1_000L);

        CoopNpcCellSnapshot.Snapshot root = CoopNpcCellSnapshot.build(
                CELL, 5L, null, List.of("f2"));

        assertEquals(CellWriteResult.CONFLICT, store.accept(CELL, WRITER,
                root.seq(), root.base(), root.hash(), 1_000L));
        assertEquals(first.hash(), store.currentHash(CELL));
    }

    private static CellStore storeWithFakeLease() {
        CellLeaseRegistry leases = new CellLeaseRegistry();
        assertEquals(CoopWriterRank.HOST,
                leases.grant(CELL, WRITER, CoopWriterRank.HOST, 1_000L).lease().rank());
        return new CellStore(leases);
    }
}
