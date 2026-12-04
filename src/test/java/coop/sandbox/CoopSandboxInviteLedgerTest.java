package coop.sandbox;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11: the invitation state machine. */
class CoopSandboxInviteLedgerTest {

    private static CoopSandboxInvite invite(long createdAt) {
        return new CoopSandboxInvite("inv-1", "host", "guest", "wolf_Standard", "Alice", "Bob",
                createdAt);
    }

    @Test
    void aFreshOfferIsPendingAndOnlyTheGuestCanAcceptIt() {
        CoopSandboxInviteLedger ledger = new CoopSandboxInviteLedger(60_000L);
        assertTrue(ledger.open(invite(1_000L), 1_100L));
        assertTrue(ledger.isPending(1_200L));
        assertEquals(CoopSandboxInviteLedger.Answer.WRONG_PLAYER,
                ledger.accept("inv-1", "stranger", 1_300L));
        assertEquals(CoopSandboxInviteLedger.Answer.ACCEPTED,
                ledger.accept("inv-1", "guest", 1_400L));
        assertEquals(CoopSandboxInviteLedger.State.ACCEPTED, ledger.stateAt(1_500L));
    }

    @Test
    void theAcceptedOfferIsConsumedExactlyOnce() {
        CoopSandboxInviteLedger ledger = new CoopSandboxInviteLedger();
        ledger.open(invite(1_000L), 1_000L);
        ledger.accept("inv-1", "guest", 2_000L);
        assertNotNull(ledger.consumeAccepted());
        assertNull(ledger.consumeAccepted());
    }

    @Test
    void anOfferExpiresPastItsTtlAndALateAcceptIsRefused() {
        CoopSandboxInviteLedger ledger = new CoopSandboxInviteLedger(10_000L);
        ledger.open(invite(1_000L), 1_000L);
        assertEquals(CoopSandboxInviteLedger.State.EXPIRED, ledger.stateAt(11_000L));
        assertEquals(CoopSandboxInviteLedger.Answer.EXPIRED,
                ledger.accept("inv-1", "guest", 12_000L));
    }

    @Test
    void aDeclineEndsTheOfferAndAStaleIdCannotStartAnArena() {
        CoopSandboxInviteLedger ledger = new CoopSandboxInviteLedger();
        ledger.open(invite(1_000L), 1_000L);
        assertEquals(CoopSandboxInviteLedger.Answer.DECLINED,
                ledger.decline("inv-1", "guest", 2_000L));
        assertEquals(CoopSandboxInviteLedger.Answer.STALE,
                ledger.accept("inv-1", "guest", 3_000L));
    }

    @Test
    void aSecondOfferSupersedesTheFirst() {
        CoopSandboxInviteLedger ledger = new CoopSandboxInviteLedger();
        ledger.open(invite(1_000L), 1_000L);
        CoopSandboxInvite second = new CoopSandboxInvite("inv-2", "host", "guest", "", "", "",
                1_500L);
        ledger.open(second, 1_500L);
        assertEquals(CoopSandboxInviteLedger.Answer.STALE,
                ledger.accept("inv-1", "guest", 2_000L));
        assertEquals(CoopSandboxInviteLedger.Answer.ACCEPTED,
                ledger.accept("inv-2", "guest", 2_100L));
    }

    @Test
    void eitherPartyMayCancelButAStrangerMayNot() {
        CoopSandboxInviteLedger ledger = new CoopSandboxInviteLedger();
        ledger.open(invite(1_000L), 1_000L);
        assertEquals(CoopSandboxInviteLedger.Answer.WRONG_PLAYER,
                ledger.cancel("inv-1", "stranger", 1_100L));
        assertEquals(CoopSandboxInviteLedger.Answer.CANCELLED,
                ledger.cancel("inv-1", "guest", 1_200L));
        assertEquals(CoopSandboxInviteLedger.Answer.STALE,
                ledger.accept("inv-1", "guest", 1_300L));
    }

    @Test
    void resetForgetsEverythingAndAnInvalidOfferIsRefused() {
        CoopSandboxInviteLedger ledger = new CoopSandboxInviteLedger();
        assertFalse(ledger.open(new CoopSandboxInvite("a", "host", "host", "", "", "", 0L), 1L));
        assertFalse(ledger.open(null, 1L));
        ledger.open(invite(1_000L), 1_000L);
        ledger.reset();
        assertFalse(ledger.isPending(1_100L));
        assertEquals(CoopSandboxInviteLedger.State.NONE, ledger.stateAt(1_100L));
    }
}
