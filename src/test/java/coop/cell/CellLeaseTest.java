package coop.cell;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The lease value: its half-open validity window and its remaining time. */
class CellLeaseTest {

    private static CellLease lease(long grantedAt, long expiresAt) {
        return new CellLease("SYSTEM:jangala", "host", CoopWriterRank.HOST, grantedAt, expiresAt);
    }

    @Test
    void aLeaseIsLiveStrictlyBeforeItsExpiry() {
        CellLease lease = lease(1_000L, 3_000L);

        assertTrue(lease.isValidAt(1_000L));
        assertTrue(lease.isValidAt(2_999L));
    }

    @Test
    void theExpiryInstantIsAlreadyExpired() {
        CellLease lease = lease(1_000L, 3_000L);

        assertFalse(lease.isValidAt(3_000L));
        assertFalse(lease.isValidAt(3_001L));
    }

    @Test
    void theGrantTimeIsNotALowerBound() {
        // A clock corrected below the grant must not revoke a lease the holder keeps renewing.
        assertTrue(lease(1_000L, 3_000L).isValidAt(0L));
    }

    @Test
    void ttlRemainingCountsDownToZero() {
        CellLease lease = lease(1_000L, 3_000L);

        assertEquals(2_000L, lease.ttlRemaining(1_000L));
        assertEquals(1L, lease.ttlRemaining(2_999L));
        assertEquals(0L, lease.ttlRemaining(3_000L));
        assertEquals(0L, lease.ttlRemaining(9_000L));
    }

    @Test
    void theFieldsAreTheOnesGranted() {
        CellLease lease = lease(10L, 20L);

        assertEquals("SYSTEM:jangala", lease.cellKey());
        assertEquals("host", lease.ownerId());
        assertEquals(CoopWriterRank.HOST, lease.rank());
        assertEquals(10L, lease.grantedAtMillis());
        assertEquals(20L, lease.expiresAtMillis());
    }

    @Test
    void aLeaseMustLastSomeTime() {
        assertThrows(IllegalArgumentException.class, () -> lease(3_000L, 2_999L));
        assertThrows(IllegalArgumentException.class, () -> lease(1_000L, 1_000L),
                "a zero-length lease is not a lease");
    }

    @Test
    void blankIdsAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new CellLease(" ", "host", CoopWriterRank.HOST, 0L, 1L));
        assertThrows(IllegalArgumentException.class,
                () -> new CellLease("cell", "", CoopWriterRank.HOST, 0L, 1L));
    }

    @Test
    void aNullRankIsRejected() {
        assertThrows(NullPointerException.class,
                () -> new CellLease("cell", "host", null, 0L, 1L));
    }
}
