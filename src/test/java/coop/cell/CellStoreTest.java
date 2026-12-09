package coop.cell;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The versioned cell state: ownership, first write, conflict, sequence order and hash churn. */
class CellStoreTest {

    private static final String CELL = "SYSTEM:jangala";
    private static final String OTHER_CELL = "SYSTEM:corvus";
    private static final String HOST = "host";
    private static final String GUEST_A = "guest-a";
    private static final String GUEST_B = "guest-b";

    private final CellLeaseRegistry leases = new CellLeaseRegistry();
    private final CellStore store = new CellStore(leases);

    @Test
    void theStoreUsesTheRegistryItWasGiven() {
        assertEquals(leases, store.leases());
    }

    @Test
    void theFirstWriteIsAcceptedFromANullBase() {
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 0L);

        CellWriteResult result = store.accept(CELL, HOST, 0L, null, "hash-1", 0L);

        assertEquals(CellWriteResult.ACCEPTED, result);
        assertEquals(new CellVersion(HOST, 0L, null), store.currentVersion(CELL));
        assertEquals("hash-1", store.currentHash(CELL));
        assertTrue(store.has(CELL));
    }

    @Test
    void aWriteWithNoLeaseAtAllIsRefused() {
        assertEquals(CellWriteResult.NO_LEASE, store.accept(CELL, HOST, 0L, null, "hash-1", 0L));
        assertFalse(store.has(CELL));
        assertNull(store.currentVersion(CELL));
        assertNull(store.currentHash(CELL));
    }

    @Test
    void aWriteBySomeoneElseIsRefusedAndLeavesNothing() {
        leases.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 0L);

        assertEquals(CellWriteResult.NOT_OWNER,
                store.accept(CELL, GUEST_B, 0L, null, "hash-1", 0L));
        assertFalse(store.has(CELL));
    }

    @Test
    void anExpiredLeaseBlocksWrites() {
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 0L);

        assertEquals(CellWriteResult.NO_LEASE,
                store.accept(CELL, HOST, 0L, null, "hash-1", 20_000L));
        assertFalse(store.has(CELL));
    }

    @Test
    void aSecondWriteMustNameAndMatchTheCurrentVersion() {
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 0L);
        CellVersion first = new CellVersion(HOST, 0L, null);
        store.accept(CELL, HOST, 0L, null, "hash-1", 0L);

        assertEquals(CellWriteResult.ACCEPTED, store.accept(CELL, HOST, 1L, first, "hash-2", 0L));
        assertEquals(new CellVersion(HOST, 1L, first), store.currentVersion(CELL));
        assertEquals("hash-2", store.currentHash(CELL));
    }

    @Test
    void aNullBaseOnAnAlreadyWrittenCellIsAConflict() {
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 0L);
        CellVersion first = new CellVersion(HOST, 0L, null);
        store.accept(CELL, HOST, 0L, null, "hash-1", 0L);

        assertEquals(CellWriteResult.CONFLICT,
                store.accept(CELL, HOST, 9L, null, "hash-9", 0L));
        assertEquals(first, store.currentVersion(CELL));
        assertEquals("hash-1", store.currentHash(CELL));
    }

    @Test
    void aBaseOnAVirginCellIsAConflict() {
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 0L);

        assertEquals(CellWriteResult.CONFLICT, store.accept(
                CELL, HOST, 1L, new CellVersion(HOST, 0L, null), "hash-1", 0L));
        assertFalse(store.has(CELL));
    }

    @Test
    void aWriteFromAStaleBaseIsAConflictThatChangesNothing() {
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 0L);
        CellVersion first = new CellVersion(HOST, 0L, null);
        CellVersion second = new CellVersion(HOST, 1L, first);
        store.accept(CELL, HOST, 0L, null, "hash-1", 0L);
        store.accept(CELL, HOST, 1L, first, "hash-2", 0L);

        // The fork: still built on the old version, with a sequence number that would otherwise pass.
        assertEquals(CellWriteResult.CONFLICT, store.accept(CELL, HOST, 2L, first, "hash-fork", 0L));
        assertEquals(second, store.currentVersion(CELL));
        assertEquals("hash-2", store.currentHash(CELL));
    }

    @Test
    void anEqualSequenceNumberIsStale() {
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 0L);
        CellVersion first = new CellVersion(HOST, 3L, null);
        store.accept(CELL, HOST, 3L, null, "hash-1", 0L);

        assertEquals(CellWriteResult.STALE_SEQ, store.accept(CELL, HOST, 3L, first, "hash-2", 0L));
        assertEquals("hash-1", store.currentHash(CELL));
    }

    @Test
    void aBackwardsSequenceNumberIsStale() {
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 0L);
        CellVersion first = new CellVersion(HOST, 5L, null);
        CellVersion second = new CellVersion(HOST, 7L, first);
        store.accept(CELL, HOST, 5L, null, "hash-1", 0L);
        store.accept(CELL, HOST, 7L, first, "hash-2", 0L);

        assertEquals(CellWriteResult.STALE_SEQ, store.accept(CELL, HOST, 6L, second, "hash-3", 0L));
        assertEquals("hash-2", store.currentHash(CELL));
    }

    @Test
    void aForwardJumpInSequenceNumbersIsLegal() {
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 0L);
        CellVersion first = new CellVersion(HOST, 1L, null);
        store.accept(CELL, HOST, 1L, null, "hash-1", 0L);

        assertEquals(CellWriteResult.ACCEPTED, store.accept(CELL, HOST, 100L, first, "hash-2", 0L));
        assertEquals(100L, store.currentVersion(CELL).seq());
    }

    @Test
    void aVersionChainGrowsOneBaseAtATime() {
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 0L);
        CellVersion v1 = new CellVersion(HOST, 0L, null);
        store.accept(CELL, HOST, 0L, null, "h1", 0L);
        store.accept(CELL, HOST, 1L, v1, "h2", 0L);
        CellVersion v2 = store.currentVersion(CELL);

        store.accept(CELL, HOST, 2L, v2, "h3", 0L);

        CellVersion v3 = store.currentVersion(CELL);
        assertEquals(v2, v3.base());
        assertEquals(v1, v3.base().base());
        assertTrue(v3.base().base().isRoot());
    }

    @Test
    void theHashOnlyChangesOnAnAcceptedWrite() {
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 0L);
        CellVersion first = new CellVersion(HOST, 0L, null);
        store.accept(CELL, HOST, 0L, null, "hash-1", 0L);

        assertNotEquals(CellWriteResult.ACCEPTED,
                store.accept(CELL, GUEST_A, 1L, first, "hash-not-owner", 0L));
        assertNotEquals(CellWriteResult.ACCEPTED,
                store.accept(CELL, HOST, 0L, first, "hash-stale", 0L));
        assertNotEquals(CellWriteResult.ACCEPTED,
                store.accept(CELL, HOST, 1L, null, "hash-conflict", 0L));

        assertEquals("hash-1", store.currentHash(CELL));
        assertEquals(first, store.currentVersion(CELL));
    }

    @Test
    void aStolenCellChangesHandsForWrites() {
        leases.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 0L);
        CellVersion first = new CellVersion(GUEST_A, 0L, null);
        store.accept(CELL, GUEST_A, 0L, null, "guest-hash", 0L);

        assertEquals(LeaseGrant.Outcome.STOLEN,
                leases.grant(CELL, HOST, CoopWriterRank.HOST, 1_000L).outcome());

        assertEquals(CellWriteResult.NOT_OWNER,
                store.accept(CELL, GUEST_A, 1L, first, "guest-hash-2", 1_000L));
        assertEquals(CellWriteResult.ACCEPTED,
                store.accept(CELL, HOST, 1L, first, "host-hash", 1_000L));
        assertEquals(HOST, store.currentVersion(CELL).writerId());
    }

    @Test
    void aGuestCannotWriteACellTheHostTookBack() {
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 0L);
        leases.release(CELL, HOST);
        leases.grant(CELL, GUEST_B, CoopWriterRank.GUEST, 0L);

        assertEquals(CellWriteResult.ACCEPTED, store.accept(CELL, GUEST_B, 0L, null, "h1", 0L));
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 10L);
        assertEquals(CellWriteResult.NOT_OWNER, store.accept(CELL, GUEST_B, 1L,
                store.currentVersion(CELL), "h2", 10L));
    }

    @Test
    void cellsAreWrittenIndependently() {
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 0L);
        leases.grant(OTHER_CELL, GUEST_A, CoopWriterRank.GUEST, 0L);

        assertEquals(CellWriteResult.ACCEPTED, store.accept(CELL, HOST, 0L, null, "h-a", 0L));
        assertEquals(CellWriteResult.NOT_OWNER,
                store.accept(OTHER_CELL, HOST, 0L, null, "h-b", 0L));
        assertEquals(CellWriteResult.ACCEPTED, store.accept(OTHER_CELL, GUEST_A, 0L, null, "h-c", 0L));

        assertEquals("h-a", store.currentHash(CELL));
        assertEquals("h-c", store.currentHash(OTHER_CELL));
        assertNotEquals(store.currentVersion(CELL), store.currentVersion(OTHER_CELL));
    }

    @Test
    void resetClearsStateButNotLeases() {
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 0L);
        store.accept(CELL, HOST, 0L, null, "hash-1", 0L);

        store.reset();

        assertFalse(store.has(CELL));
        assertNull(store.currentVersion(CELL));
        assertNull(store.currentHash(CELL));
        assertEquals(HOST, leases.ownerOf(CELL, 0L).ownerId(),
                "cell state and the right to simulate it are reset separately");
        assertEquals(CellWriteResult.ACCEPTED, store.accept(CELL, HOST, 0L, null, "hash-2", 0L));
    }

    @Test
    void resettingTheRegistryTooGivesTheWholeModelBack() {
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 0L);
        store.accept(CELL, HOST, 0L, null, "hash-1", 0L);

        store.reset();
        leases.reset();

        assertEquals(CellWriteResult.NO_LEASE, store.accept(CELL, HOST, 0L, null, "hash-2", 0L));
    }

    @Test
    void theSameOperationsProduceTheSameState() {
        String first = runScenario(new CellLeaseRegistry());
        String second = runScenario(new CellLeaseRegistry());

        assertEquals(first, second);
    }

    @Test
    void aScenarioReplayedOnAFreshStoreMatchesTheFirstRun() {
        CellLeaseRegistry local = new CellLeaseRegistry();
        String first = runScenario(local);
        local.reset();
        String second = runScenario(local);

        assertEquals(first, second);
    }

    @Test
    void unknownCellsHaveNoVersionOrHash() {
        assertFalse(store.has("SYSTEM:nowhere"));
        assertNull(store.currentVersion("SYSTEM:nowhere"));
        assertNull(store.currentHash("SYSTEM:nowhere"));
    }

    @Test
    void malformedArgumentsAreProgrammingErrors() {
        leases.grant(CELL, HOST, CoopWriterRank.HOST, 0L);

        assertThrows(IllegalArgumentException.class,
                () -> store.accept(" ", HOST, 0L, null, "h", 0L));
        assertThrows(IllegalArgumentException.class,
                () -> store.accept(CELL, " ", 0L, null, "h", 0L));
        assertThrows(IllegalArgumentException.class,
                () -> store.accept(CELL, HOST, 0L, null, " ", 0L));
        assertThrows(IllegalArgumentException.class,
                () -> store.accept(CELL, HOST, -1L, null, "h", 0L));
        assertThrows(NullPointerException.class,
                () -> store.accept(CELL, HOST, 0L, null, null, 0L));
    }

    /** One deterministic script of grants, accepted writes and refusals, rendered as text. */
    private static String runScenario(CellLeaseRegistry registry) {
        CellStore cells = new CellStore(registry);
        StringBuilder log = new StringBuilder();

        registry.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 0L);
        log.append(cells.accept(CELL, GUEST_A, 0L, null, "g1", 0L)).append(' ');
        CellVersion g1 = cells.currentVersion(CELL);
        log.append(cells.accept(CELL, GUEST_A, 1L, g1, "g2", 0L)).append(' ');
        log.append(cells.accept(CELL, GUEST_A, 0L, g1, "g1-again", 0L)).append(' ');
        log.append(cells.accept(CELL, GUEST_B, 2L, cells.currentVersion(CELL), "hijack", 0L)).append(' ');
        registry.grant(CELL, HOST, CoopWriterRank.HOST, 5_000L);
        log.append(cells.accept(CELL, HOST, 2L, cells.currentVersion(CELL), "h1", 5_000L)).append(' ');
        log.append(cells.accept(CELL, HOST, 2L, cells.currentVersion(CELL), "h1-dup", 5_000L)).append(' ');
        log.append(cells.accept(CELL, HOST, 3L, null, "h-early", 5_000L)).append(' ');
        log.append(cells.currentVersion(CELL)).append(' ').append(cells.currentHash(CELL));

        return log.toString();
    }
}
