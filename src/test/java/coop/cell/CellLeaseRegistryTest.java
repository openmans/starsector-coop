package coop.cell;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The lease table: TTL, expiry, renewal, rank-based steal, release and sweep. */
class CellLeaseRegistryTest {

    private static final String CELL = "SYSTEM:jangala";
    private static final String OTHER_CELL = "SYSTEM:corvus";
    private static final String HOST = "host";
    private static final String GUEST_A = "guest-a";
    private static final String GUEST_B = "guest-b";

    private final CellLeaseRegistry registry = new CellLeaseRegistry();

    @Test
    void theDefaultTtlIsTheDecidedTwentySeconds() {
        assertEquals(20_000L, CellLeaseRegistry.DEFAULT_TTL_MILLIS);
        assertEquals(20_000L, new CellLeaseRegistry().ttlMillis());
    }

    @Test
    void aGrantOnAFreeCellSucceeds() {
        LeaseGrant grant = registry.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 1_000L);

        assertEquals(LeaseGrant.Outcome.GRANTED, grant.outcome());
        assertTrue(grant.granted());
        assertEquals(new CellLease(CELL, GUEST_A, CoopWriterRank.GUEST, 1_000L, 21_000L), grant.lease());
        assertEquals(grant.lease(), registry.ownerOf(CELL, 1_000L));
    }

    @Test
    void aGrantDiesExactlyAtItsExpiry() {
        registry.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 0L);

        assertNotNull(registry.ownerOf(CELL, 19_999L));
        assertNull(registry.ownerOf(CELL, 20_000L));
    }

    @Test
    void theExpiredEntryIsGoneAfterItIsObserved() {
        registry.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 0L);

        assertNull(registry.ownerOf(CELL, 20_000L));
        assertTrue(registry.sweepExpired(20_000L).isEmpty(),
                "an expired lease observed by ownerOf must already be removed");
    }

    @Test
    void aSecondGrantByTheSameOwnerRenewsInsteadOfRefreshingTheGrantTime() {
        registry.grant(CELL, HOST, CoopWriterRank.HOST, 1_000L);

        LeaseGrant grant = registry.grant(CELL, HOST, CoopWriterRank.HOST, 6_000L);

        assertEquals(LeaseGrant.Outcome.RENEWED, grant.outcome());
        assertTrue(grant.granted());
        assertEquals(1_000L, grant.lease().grantedAtMillis(), "renewal keeps the original grant time");
        assertEquals(26_000L, grant.lease().expiresAtMillis());
        assertEquals(grant.lease(), registry.ownerOf(CELL, 6_000L));
    }

    @Test
    void renewalNeverReRanksTheHolder() {
        registry.grant(CELL, GUEST_A, CoopWriterRank.HOST, 0L);

        LeaseGrant grant = registry.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 1_000L);

        assertEquals(LeaseGrant.Outcome.RENEWED, grant.outcome());
        assertEquals(CoopWriterRank.HOST, grant.lease().rank(),
                "a self-asserted downgrade (or upgrade) must not re-rank a live holder");
    }

    @Test
    void anEqualRankChallengerIsRefused() {
        CellLease held = registry.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 0L).lease();

        LeaseGrant grant = registry.grant(CELL, GUEST_B, CoopWriterRank.GUEST, 100L);

        assertEquals(LeaseGrant.Outcome.DENIED, grant.outcome());
        assertFalse(grant.granted());
        assertSame(held, grant.lease(), "a refusal must report the incumbent's lease");
        assertEquals(GUEST_A, registry.ownerOf(CELL, 100L).ownerId());
    }

    @Test
    void aGuestIsRefusedOneMillisecondBeforeTheHolderExpires() {
        registry.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 0L);

        assertFalse(registry.grant(CELL, GUEST_B, CoopWriterRank.GUEST, 19_999L).granted());
        assertEquals(LeaseGrant.Outcome.GRANTED,
                registry.grant(CELL, GUEST_B, CoopWriterRank.GUEST, 20_000L).outcome(),
                "once the lease is dead there is nothing to steal");
    }

    @Test
    void theHostStealsALiveGuestLease() {
        registry.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 0L);

        LeaseGrant grant = registry.grant(CELL, HOST, CoopWriterRank.HOST, 1_000L);

        assertEquals(LeaseGrant.Outcome.STOLEN, grant.outcome());
        assertTrue(grant.granted());
        assertEquals(HOST, grant.lease().ownerId());
        assertEquals(CoopWriterRank.HOST, grant.lease().rank());
        assertEquals(21_000L, grant.lease().expiresAtMillis());
        assertEquals(HOST, registry.ownerOf(CELL, 1_000L).ownerId());
    }

    @Test
    void aGuestCannotStealALiveHostLease() {
        registry.grant(CELL, HOST, CoopWriterRank.HOST, 0L);

        LeaseGrant grant = registry.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 1_000L);

        assertEquals(LeaseGrant.Outcome.DENIED, grant.outcome());
        assertEquals(HOST, registry.ownerOf(CELL, 1_000L).ownerId());
    }

    @Test
    void anExpiredLeaseIsGrantedFreshRatherThanStolen() {
        registry.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 0L);

        LeaseGrant grant = registry.grant(CELL, GUEST_B, CoopWriterRank.GUEST, 20_000L);

        assertEquals(LeaseGrant.Outcome.GRANTED, grant.outcome());
        assertEquals(GUEST_B, registry.ownerOf(CELL, 20_000L).ownerId());
    }

    @Test
    void renewExtendsOnlyForTheHolder() {
        CellLease held = registry.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 0L).lease();

        assertFalse(registry.renew(CELL, GUEST_B, 1_000L));
        assertEquals(held, registry.ownerOf(CELL, 1_000L), "a stranger's renew must change nothing");

        assertTrue(registry.renew(CELL, GUEST_A, 1_000L));
        CellLease renewed = registry.ownerOf(CELL, 1_000L);
        assertEquals(0L, renewed.grantedAtMillis());
        assertEquals(21_000L, renewed.expiresAtMillis());
    }

    @Test
    void renewAfterExpiryFailsAndLeavesNothingBehind() {
        registry.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 0L);

        assertFalse(registry.renew(CELL, GUEST_A, 20_000L));
        assertNull(registry.ownerOf(CELL, 20_000L));
    }

    @Test
    void renewOfAnUnknownCellFails() {
        assertFalse(registry.renew("SYSTEM:nowhere", GUEST_A, 0L));
    }

    @Test
    void releaseByTheHolderFreesTheCell() {
        registry.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 0L);

        registry.release(CELL, GUEST_A);

        assertNull(registry.ownerOf(CELL, 0L));
        assertEquals(LeaseGrant.Outcome.GRANTED,
                registry.grant(CELL, GUEST_B, CoopWriterRank.GUEST, 0L).outcome());
    }

    @Test
    void releaseByAnyoneElseIsIgnored() {
        registry.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 0L);

        registry.release(CELL, GUEST_B);

        assertEquals(GUEST_A, registry.ownerOf(CELL, 0L).ownerId());
    }

    @Test
    void sweepRemovesOnlyExpiredLeasesInKeyOrder() {
        CellLeaseRegistry shortTtl = new CellLeaseRegistry(1_000L);
        shortTtl.grant("SYSTEM:b", GUEST_A, CoopWriterRank.GUEST, 0L);
        shortTtl.grant("SYSTEM:a", GUEST_A, CoopWriterRank.GUEST, 0L);
        shortTtl.grant("SYSTEM:c", GUEST_A, CoopWriterRank.GUEST, 500L);

        List<String> removed = shortTtl.sweepExpired(1_000L);

        assertEquals(List.of("SYSTEM:a", "SYSTEM:b"), removed);
        assertNotNull(shortTtl.ownerOf("SYSTEM:c", 1_000L));
        assertNull(shortTtl.ownerOf("SYSTEM:a", 1_000L));
    }

    @Test
    void sweepOnAnEmptyTableIsEmpty() {
        assertTrue(registry.sweepExpired(0L).isEmpty());
    }

    @Test
    void resetForgetsEveryLease() {
        registry.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 0L);
        registry.grant(OTHER_CELL, HOST, CoopWriterRank.HOST, 0L);

        registry.reset();

        assertNull(registry.ownerOf(CELL, 0L));
        assertNull(registry.ownerOf(OTHER_CELL, 0L));
        assertTrue(registry.sweepExpired(0L).isEmpty());
    }

    @Test
    void aCustomTtlIsHonoured() {
        CellLeaseRegistry shortTtl = new CellLeaseRegistry(500L);

        CellLease lease = shortTtl.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 2_000L).lease();

        assertEquals(2_500L, lease.expiresAtMillis());
        assertTrue(lease.isValidAt(2_499L));
        assertFalse(lease.isValidAt(2_500L));
    }

    @Test
    void aNonPositiveTtlIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new CellLeaseRegistry(0L));
        assertThrows(IllegalArgumentException.class, () -> new CellLeaseRegistry(-1L));
    }

    @Test
    void blankIdentifiersAndNullRankAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> registry.grant(" ", GUEST_A, CoopWriterRank.GUEST, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> registry.grant(CELL, "", CoopWriterRank.GUEST, 0L));
        assertThrows(NullPointerException.class,
                () -> registry.grant(CELL, GUEST_A, null, 0L));
        assertThrows(IllegalArgumentException.class, () -> registry.ownerOf(" ", 0L));
        assertThrows(IllegalArgumentException.class, () -> registry.renew(CELL, " ", 0L));
        assertThrows(IllegalArgumentException.class, () -> registry.release("", GUEST_A));
    }

    @Test
    void cellsDoNotShareLeases() {
        registry.grant(CELL, GUEST_A, CoopWriterRank.GUEST, 0L);

        assertNull(registry.ownerOf(OTHER_CELL, 0L));
        assertEquals(LeaseGrant.Outcome.GRANTED,
                registry.grant(OTHER_CELL, GUEST_B, CoopWriterRank.GUEST, 0L).outcome());
    }
}
