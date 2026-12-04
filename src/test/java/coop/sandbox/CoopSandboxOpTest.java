package coop.sandbox;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11: every command's wire form. */
class CoopSandboxOpTest {

    private static CoopSandboxOp roundTrip(CoopSandboxOp op) {
        return CoopSandboxOp.decode(op.encode());
    }

    @Test
    void aSpawnRoundTripsItsPositionNameAndTeam() {
        CoopSandboxOp op = CoopSandboxOp.spawn("op-1", "guest", "wolf", "wolf_Standard",
                "Wolf | One", 120f, -30f, 1.5f, 1);
        CoopSandboxOp decoded = roundTrip(op);
        assertNotNull(decoded);
        assertEquals(CoopSandboxOp.Kind.SPAWN, decoded.kind());
        assertEquals("guest", decoded.authorPlayerId());
        assertEquals("Wolf | One", decoded.name());
        assertEquals(120f, decoded.x());
        assertEquals(-30f, decoded.y());
        assertEquals(1.5f, decoded.facing());
        assertEquals(1, decoded.team());
        assertTrue(decoded.isValid());
    }

    @Test
    void aRefitCarriesTheWholeFit() {
        CoopSandboxFit fit = CoopSandboxFit.empty().withWeapon("ws1", "autocannon")
                .withHullMod("heavyauth", true).withSMod("heavyauth", true)
                .withVents(10).withCaps(12);
        CoopSandboxOp op = CoopSandboxOp.refit("op-2", "host", 42, fit);
        CoopSandboxOp decoded = roundTrip(op);
        assertNotNull(decoded);
        assertEquals(42, decoded.netId());
        assertEquals(fit, decoded.fit());
    }

    @Test
    void theAiTeamSeatAndRemoveCommandsKeepTheirFields() {
        assertFalse(roundTrip(CoopSandboxOp.ai("o", "host", 7, false)).aiEnabled());
        assertEquals(1, roundTrip(CoopSandboxOp.team("o", "host", 7, 1)).team());
        assertEquals(7, roundTrip(CoopSandboxOp.seat("o", "guest", 7)).netId());
        assertEquals(0, roundTrip(CoopSandboxOp.releaseSeat("o", "guest")).netId());
        assertEquals(0, roundTrip(CoopSandboxOp.remove("o", "host", 0)).netId());
        assertEquals(CoopSandboxOp.Kind.CLEAR, roundTrip(CoopSandboxOp.clear("o", "host")).kind());
        assertEquals(CoopSandboxOp.Kind.STATE, roundTrip(CoopSandboxOp.state("o", "host")).kind());
    }

    @Test
    void everyFactoryProducesAValidCommand() {
        assertTrue(CoopSandboxOp.spawn("o", "h", "wolf", "", "", 0f, 0f, 0f, 0).isValid());
        assertTrue(CoopSandboxOp.remove("o", "h", 3).isValid());
        assertTrue(CoopSandboxOp.clear("o", "h").isValid());
        assertTrue(CoopSandboxOp.refit("o", "h", 3, CoopSandboxFit.empty()).isValid());
        assertTrue(CoopSandboxOp.ai("o", "h", 3, true).isValid());
        assertTrue(CoopSandboxOp.team("o", "h", 3, 1).isValid());
        assertTrue(CoopSandboxOp.seat("o", "h", 3).isValid());
        assertTrue(CoopSandboxOp.releaseSeat("o", "h").isValid());
    }

    @Test
    void aCommandWithoutAnIdOrItsRequiredFieldIsInvalid() {
        assertFalse(CoopSandboxOp.spawn("", "h", "wolf", "", "", 0f, 0f, 0f, 0).isValid());
        assertFalse(CoopSandboxOp.spawn("o", "h", "", "", "", 0f, 0f, 0f, 0).isValid());
        assertFalse(CoopSandboxOp.refit("o", "h", 0, CoopSandboxFit.empty()).isValid());
        assertFalse(CoopSandboxOp.ai("o", "h", 0, true).isValid());
    }

    @Test
    void malformedBodiesAndForeignVersionsDecodeToNull() {
        assertNull(CoopSandboxOp.decode(null));
        assertNull(CoopSandboxOp.decode(""));
        assertNull(CoopSandboxOp.decode("SBXOP1|NOPE|o|h|0"));
        assertNull(CoopSandboxOp.decode("PVP1|SPAWN|o|h|0"));
        assertNull(CoopSandboxOp.decode("SBXOP1|SPAWN|o|h|0|wolf"));
    }

    @Test
    void theDescriptionNamesTheAuthorAndTheAction() {
        assertTrue(CoopSandboxOp.spawn("o", "alice", "wolf", "", "", 0f, 0f, 0f, 1).describe()
                .contains("alice"));
        assertTrue(CoopSandboxOp.spawn("o", "alice", "wolf", "", "", 0f, 0f, 0f, 1).describe()
                .contains("enemy"));
        assertTrue(CoopSandboxOp.clear("o", "bob").describe().contains("every unseated hull"));
    }

    @Test
    void aPipeInTheOpIdOrAuthorCannotSplitTheFrame() {
        CoopSandboxOp op = CoopSandboxOp.remove("op|1", "au|thor", 5);
        CoopSandboxOp decoded = roundTrip(op);
        assertNotNull(decoded);
        assertEquals("op|1", decoded.opId());
        assertEquals("au|thor", decoded.authorPlayerId());
        assertEquals(5, decoded.netId());
    }
}
