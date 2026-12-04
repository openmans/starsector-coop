package coop.sandbox;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11: offer/reply wire and the ledger's one-arena-at-a-time rule. */
class CoopSandboxInviteTest {

    private static CoopSandboxInvite invite() {
        return new CoopSandboxInvite("s-sandbox-1", "host", "guest", "wolf_Standard",
                "Alice", "Bob", 1_000L);
    }

    @Test
    void anOfferRoundTripsIncludingNamesWithPipes() {
        CoopSandboxInvite value = new CoopSandboxInvite("s-sandbox-1", "host", "guest",
                "wolf_Standard", "Ali|ce", "B|ob", 1_000L);
        CoopSandboxInvite decoded = CoopSandboxInvite.decodeOffer(
                CoopSandboxInvite.encodeOffer(value));
        assertNotNull(decoded);
        assertEquals(value, decoded);
        assertTrue(decoded.guestName().contains("|"));
    }

    @Test
    void aReplyRoundTripsAndAnAcceptIsAccepted() {
        CoopSandboxInvite.Reply reply = new CoopSandboxInvite.Reply("s-sandbox-1",
                CoopSandboxInvite.Kind.ACCEPT, "");
        CoopSandboxInvite.Reply decoded = CoopSandboxInvite.decodeReply(
                CoopSandboxInvite.encodeReply(reply));
        assertNotNull(decoded);
        assertTrue(decoded.accepted());
        assertEquals(CoopSandboxInvite.Kind.ACCEPT, decoded.kind());
    }

    @Test
    void malformedAndForeignBodiesAreRefused() {
        assertNull(CoopSandboxInvite.decodeOffer(null));
        assertNull(CoopSandboxInvite.decodeOffer("SBX1|O|only"));
        assertNull(CoopSandboxInvite.decodeOffer("PVP1|O|a|b|c|d|e|f|1"));
        assertNull(CoopSandboxInvite.decodeReply("SBX1|A|"));
        assertNull(CoopSandboxInvite.decodeReply("SBX1|O|id|reason"));
    }

    @Test
    void anInviteIdIsDeterministicPerSessionAndCounter() {
        assertEquals("sess-sandbox-0", CoopSandboxInvite.newInviteId("sess", 0));
        assertEquals("sess-sandbox-4", CoopSandboxInvite.newInviteId("sess", 4));
        assertEquals("session-sandbox-1", CoopSandboxInvite.newInviteId("", 1));
    }

    @Test
    void anInviteBecomesTheArenaSetup() {
        CoopSandboxSetup setup = invite().toSetup();
        assertEquals("s-sandbox-1", setup.arenaId());
        assertEquals("host", setup.hostPlayerId());
        assertEquals("guest", setup.guestPlayerId());
        assertEquals("wolf_Standard", setup.hostShipVariantId());
        assertTrue(setup.isValid());
    }

    @Test
    void anInviteThatNamesOnePlayerIsInvalid() {
        assertFalse(new CoopSandboxInvite("a", "host", "host", "", "", "", 0L).isValid());
        assertFalse(new CoopSandboxInvite("", "host", "guest", "", "", "", 0L).isValid());
    }
}
