package coop.pvp;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R5: the guest's consent, and the wire form it travels in.
 *
 * <p>Two things must be true for the arena to be safe: no accept starts an arena the host did not
 * offer, and no offer outlives the host's willingness to start it. Both are rows here.
 */
class CoopPvpInviteTest {

    private static CoopPvpInvite invite(long createdAt) {
        return new CoopPvpInvite("inv-1", "host", "guest-1", "hound_Standard", "wolf_Standard",
                "Hound", "Wolf", createdAt);
    }

    private static CoopPvpInviteLedger ledger() {
        return new CoopPvpInviteLedger(10_000L);
    }

    // ---- ledger ---------------------------------------------------------------------------------

    @Test
    void anOfferIsPendingUntilTheGuestAnswers() {
        CoopPvpInviteLedger ledger = ledger();
        assertTrue(ledger.open(invite(0L), 0L));
        assertTrue(ledger.isPending(0L));
        assertEquals("inv-1", ledger.pendingInviteId(0L));
        assertEquals(CoopPvpInviteLedger.State.PENDING, ledger.stateAt(0L));

        assertEquals(CoopPvpInviteLedger.Answer.ACCEPTED, ledger.accept("inv-1", "guest-1", 1_000L));
        assertEquals(CoopPvpInviteLedger.State.ACCEPTED, ledger.stateAt(1_000L));
        assertNull(ledger.pendingAt(1_000L));
    }

    @Test
    void onlyTheInvitedGuestCanAnswer() {
        CoopPvpInviteLedger ledger = ledger();
        ledger.open(invite(0L), 0L);
        assertEquals(CoopPvpInviteLedger.Answer.WRONG_PLAYER,
                ledger.accept("inv-1", "host", 1_000L));
        assertEquals(CoopPvpInviteLedger.Answer.WRONG_PLAYER,
                ledger.accept("inv-1", "somebody-else", 1_000L));
        assertEquals(CoopPvpInviteLedger.State.PENDING, ledger.stateAt(1_000L));
    }

    @Test
    void anAnswerToAnotherInviteIsStale() {
        CoopPvpInviteLedger ledger = ledger();
        ledger.open(invite(0L), 0L);
        assertEquals(CoopPvpInviteLedger.Answer.STALE, ledger.accept("inv-2", "guest-1", 1_000L));
        assertEquals(CoopPvpInviteLedger.State.PENDING, ledger.stateAt(1_000L),
                "a stranger's answer must not close the real offer");
    }

    @Test
    void anOfferExpiresAfterItsTtl() {
        CoopPvpInviteLedger ledger = ledger();
        ledger.open(invite(0L), 0L);
        assertEquals(CoopPvpInviteLedger.Answer.EXPIRED, ledger.accept("inv-1", "guest-1", 10_000L));
        assertEquals(CoopPvpInviteLedger.State.EXPIRED, ledger.stateAt(10_000L));
        assertNull(ledger.pendingAt(10_000L));
    }

    @Test
    void aSecondOfferSupersedesTheFirst() {
        CoopPvpInviteLedger ledger = ledger();
        ledger.open(invite(0L), 0L);
        CoopPvpInvite second = new CoopPvpInvite("inv-2", "host", "guest-1", "h", "w", "H", "W", 1_000L);
        assertTrue(ledger.open(second, 1_000L));
        assertEquals("inv-2", ledger.pendingInviteId(1_000L));
        assertEquals(CoopPvpInviteLedger.Answer.STALE,
                ledger.accept("inv-1", "guest-1", 2_000L),
                "the old invitation is no longer the one the host would honour");
        assertEquals(CoopPvpInviteLedger.Answer.ACCEPTED,
                ledger.accept("inv-2", "guest-1", 2_000L));
    }

    @Test
    void anAcceptedOfferIsConsumedExactlyOnce() {
        CoopPvpInviteLedger ledger = ledger();
        ledger.open(invite(0L), 0L);
        ledger.accept("inv-1", "guest-1", 1_000L);
        assertNotNull(ledger.consumeAccepted());
        assertNull(ledger.consumeAccepted(), "a duplicated accept must not start a second arena");
        assertEquals(CoopPvpInviteLedger.State.NONE, ledger.stateAt(1_000L));
    }

    @Test
    void aDeclineIsFinalAndNotAStart() {
        CoopPvpInviteLedger ledger = ledger();
        ledger.open(invite(0L), 0L);
        assertEquals(CoopPvpInviteLedger.Answer.DECLINED, ledger.decline("inv-1", "guest-1", 1_000L));
        assertEquals(CoopPvpInviteLedger.State.DECLINED, ledger.stateAt(1_000L));
        assertNull(ledger.consumeAccepted());
        assertEquals(CoopPvpInviteLedger.Answer.STALE, ledger.accept("inv-1", "guest-1", 2_000L),
                "a late yes after a no does not overturn it");
    }

    @Test
    void aCancelOnlyComesFromOneOfTheTwoPlayersAndEndsTheOffer() {
        CoopPvpInviteLedger ledger = ledger();
        ledger.open(invite(0L), 0L);
        assertEquals(CoopPvpInviteLedger.Answer.WRONG_PLAYER,
                ledger.cancel("inv-1", "stranger", 1_000L));
        assertEquals(CoopPvpInviteLedger.State.PENDING, ledger.stateAt(1_000L));
        assertEquals(CoopPvpInviteLedger.Answer.CANCELLED, ledger.cancel("inv-1", "host", 1_000L));
        assertEquals(CoopPvpInviteLedger.State.CANCELLED, ledger.stateAt(1_000L));
        assertNull(ledger.consumeAccepted());
    }

    @Test
    void anInvalidOfferIsNeverPending() {
        CoopPvpInviteLedger ledger = ledger();
        assertFalse(ledger.open(null, 0L));
        assertFalse(ledger.open(new CoopPvpInvite("", "host", "guest", "h", "w", "H", "W", 0L), 0L));
        assertEquals(CoopPvpInviteLedger.State.NONE, ledger.stateAt(0L));
    }

    // ---- wire -----------------------------------------------------------------------------------

    @Test
    void anOfferRoundTripsThroughItsBody() {
        CoopPvpInvite original = invite(123L);
        CoopPvpInvite decoded = CoopPvpInvite.decodeOffer(CoopPvpInvite.encodeOffer(original));
        assertNotNull(decoded);
        assertEquals(original, decoded);
    }

    @Test
    void aReplyRoundTripsThroughItsBody() {
        CoopPvpInvite.Reply reply = new CoopPvpInvite.Reply("inv-1",
                CoopPvpInvite.Kind.DECLINE, "declined by the guest");
        CoopPvpInvite.Reply decoded = CoopPvpInvite.decodeReply(CoopPvpInvite.encodeReply(reply));
        assertNotNull(decoded);
        assertEquals(reply, decoded);
        assertFalse(decoded.accepted());
    }

    @Test
    void theWireFormSurvivesDelimitersInFreeText() {
        CoopPvpInvite tricky = new CoopPvpInvite("inv|1", "host|x", "guest-1", "h", "w",
                "Hound | custom", "Wolf\nclass", 7L);
        CoopPvpInvite decoded = CoopPvpInvite.decodeOffer(CoopPvpInvite.encodeOffer(tricky));
        assertNotNull(decoded);
        assertEquals("Hound | custom", decoded.hostShipName());
        assertEquals("Wolf\nclass", decoded.guestShipName());
        assertEquals("inv|1", decoded.inviteId());
    }

    @Test
    void aBodyFromAnUnknownVersionOrKindIsRefused() {
        assertNull(CoopPvpInvite.decodeOffer("PVP2|O|inv-1|host|guest|h|w|H|W|0"));
        assertNull(CoopPvpInvite.decodeOffer("PVP1|A|inv-1|host|guest|h|w|H|W|0"));
        assertNull(CoopPvpInvite.decodeReply("PVP1|O|inv-1|host|guest|h|w|H|W|0"));
        assertNull(CoopPvpInvite.decodeReply("PVP1|A|"));
        assertNull(CoopPvpInvite.decodeOffer(null));
        assertNull(CoopPvpInvite.decodeReply(""));
    }

    @Test
    void inviteIdsAreDeterministicAndDistinctPerSessionCounter() {
        assertEquals("sess-pvp-1", CoopPvpInvite.newInviteId("sess", 1L));
        assertEquals("sess-pvp-2", CoopPvpInvite.newInviteId("sess", 2L));
        assertEquals("session-pvp-0", CoopPvpInvite.newInviteId("", -1L));
    }

    @Test
    void anInviteBecomesTheSetupItProposed() {
        CoopPvpSetup setup = invite(0L).toSetup();
        assertEquals("inv-1", setup.arenaId());
        assertEquals("host", setup.hostPlayerId());
        assertEquals("guest-1", setup.guestPlayerId());
        assertEquals("hound_Standard", setup.hostShipVariantId());
        assertEquals("wolf_Standard", setup.guestShipVariantId());
        assertTrue(setup.isValid());
    }
}
