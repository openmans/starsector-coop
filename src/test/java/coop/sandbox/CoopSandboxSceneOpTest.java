package coop.sandbox;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11.2: the scene commands' wire form and their validation. */
class CoopSandboxSceneOpTest {

    private static CoopSandboxSceneOp roundTrip(CoopSandboxSceneOp op) {
        return CoopSandboxSceneOp.decode(op.encode());
    }

    @Test
    void aTeleportCarriesTheHullAndThePoint() {
        CoopSandboxSceneOp decoded = roundTrip(
                CoopSandboxSceneOp.teleport("op-1", "guest", 7, 1200.5f, -340.25f));
        assertNotNull(decoded);
        assertEquals(CoopSandboxSceneOp.Kind.TELEPORT, decoded.kind());
        assertEquals(7, decoded.netId());
        assertEquals(1200.5f, decoded.a());
        assertEquals(-340.25f, decoded.b());
        assertEquals("guest", decoded.authorPlayerId());
        assertTrue(decoded.describe().contains("teleports"));
    }

    @Test
    void rotateCloneKillAndFractionsKeepTheirNumbers() {
        CoopSandboxSceneOp rotate = roundTrip(CoopSandboxSceneOp.rotate("o", "host", 4, 2));
        assertNotNull(rotate);
        assertEquals(2f, rotate.a());
        assertTrue(rotate.describe().contains("180"));

        CoopSandboxSceneOp clone = roundTrip(CoopSandboxSceneOp.clone("o", "host", 9, -60f, 40f));
        assertNotNull(clone);
        assertEquals(9, clone.netId());
        assertEquals(-60f, clone.a());
        assertEquals(40f, clone.b());

        CoopSandboxSceneOp kill = roundTrip(CoopSandboxSceneOp.kill("o", "guest", 3));
        assertNotNull(kill);
        assertEquals(3, kill.netId());

        assertEquals(0.4f, roundTrip(CoopSandboxSceneOp.hp("o", "host", 2, 0.4f)).a());
        assertEquals(0.9f, roundTrip(CoopSandboxSceneOp.flux("o", "host", 2, 0.9f)).a());
        assertEquals(0.25f, roundTrip(CoopSandboxSceneOp.cr("o", "host", 2, 0.25f)).a());
    }

    @Test
    void theTogglesAndTheTeamCarryTheSide() {
        CoopSandboxSceneOp invuln = roundTrip(CoopSandboxSceneOp.invuln("o", "host", 5, true));
        assertNotNull(invuln);
        assertTrue(invuln.flag());
        CoopSandboxSceneOp frozen = roundTrip(CoopSandboxSceneOp.freeze("o", "host", 5, false));
        assertNotNull(frozen);
        assertFalse(frozen.flag());
        CoopSandboxSceneOp neutral = roundTrip(
                CoopSandboxSceneOp.team("o", "guest", 5, CoopSandboxShip.TEAM_NEUTRAL));
        assertNotNull(neutral);
        assertEquals(CoopSandboxShip.TEAM_NEUTRAL, neutral.team());
        assertTrue(neutral.describe().contains("neutral"));
    }

    @Test
    void timeAndSpawnPointRoundTripTheirEnumValues() {
        CoopSandboxSceneOp half = roundTrip(CoopSandboxSceneOp.time("o", "host", 0.5f));
        assertNotNull(half);
        assertEquals(0.5f, half.a());
        assertTrue(half.describe().contains("0.5x"));

        CoopSandboxSceneOp line = roundTrip(CoopSandboxSceneOp.spawnPoint("o", "host",
                CoopSandboxControls.SpawnPoint.LINE));
        assertNotNull(line);
        assertEquals(CoopSandboxControls.SpawnPoint.LINE.ordinal(), line.team());
        assertTrue(line.describe().contains("line of battle"));
    }

    @Test
    void clearResetWaveAndPresetKeepTheTextAndTheAnchor() {
        CoopSandboxSceneOp clear = roundTrip(CoopSandboxSceneOp.clearAll("o", "host"));
        assertNotNull(clear);
        assertEquals(CoopSandboxSceneOp.Kind.CLEAR_ALL, clear.kind());

        CoopSandboxSceneOp reset = roundTrip(CoopSandboxSceneOp.reset("o", "host", 10f, -20f));
        assertNotNull(reset);
        assertEquals(10f, reset.a());
        assertEquals(-20f, reset.b());

        CoopSandboxSceneOp wave = roundTrip(
                CoopSandboxSceneOp.wave("o", "guest", "frigates3", -300f, 900f));
        assertNotNull(wave);
        assertEquals("frigates3", wave.text());
        assertEquals(-300f, wave.a());

        CoopSandboxSceneOp preset = roundTrip(
                CoopSandboxSceneOp.preset("o", "guest", "shield", 0f, 0f));
        assertNotNull(preset);
        assertEquals("shield", preset.text());
        assertTrue(preset.describe().contains("shield"));
    }

    @Test
    void aTextWithASeparatorCannotSplitTheRecord() {
        CoopSandboxSceneOp preset = roundTrip(
                CoopSandboxSceneOp.preset("o", "guest", "a|b\nc", 0f, 0f));
        assertNotNull(preset);
        assertEquals("a|b\nc", preset.text());
    }

    @Test
    void malformedFramesDecodeToNull() {
        assertNull(CoopSandboxSceneOp.decode(null));
        assertNull(CoopSandboxSceneOp.decode(""));
        assertNull(CoopSandboxSceneOp.decode("SBXSC1|TELEPORT|o|host|0|1|2|0|0|x"));
        assertNull(CoopSandboxSceneOp.decode("SBXS1|TELEPORT|o|host|1|1|2|0|0|x"));
        assertNull(CoopSandboxSceneOp.decode("SBXSC1|NONSENSE|o|host|1|1|2|0|0|x"));
        assertNull(CoopSandboxSceneOp.decode("SBXSC1|PRESET|o|host|0|1|2|0|0|"));
        assertNull(CoopSandboxSceneOp.decode("SBXSC1|TIME|o|host|0|0.75|0|0|0|"));
        assertNull(CoopSandboxSceneOp.decode("SBXSC1|HP|o|host|1|4.0|0|0|0|"));
        assertNull(CoopSandboxSceneOp.decode("SBXSC1|ROTATE|o|host|1|9|0|0|0|"));
    }

    @Test
    void aKindWithAMissingOperationIdIsNeverValid() {
        assertFalse(new CoopSandboxSceneOp(CoopSandboxSceneOp.Kind.CLEAR_ALL, "", "host", 0,
                0f, 0f, 0, false, "").isValid());
    }
}
