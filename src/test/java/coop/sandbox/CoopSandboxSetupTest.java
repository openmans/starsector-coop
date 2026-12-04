package coop.sandbox;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11: the arena setup and its INIT group. */
class CoopSandboxSetupTest {

    @Test
    void theOrdinaryShapeNamesTwoDifferentPilots() {
        CoopSandboxSetup setup = CoopSandboxSetup.create("a1", "host", "guest", "wolf_Standard");
        assertTrue(setup.isValid());
        assertEquals(CoopSandboxSetup.Role.HOST, setup.roleOf("host"));
        assertEquals(CoopSandboxSetup.Role.GUEST, setup.roleOf("guest"));
        assertEquals(CoopSandboxSetup.Role.NONE, setup.roleOf("stranger"));
        assertEquals(CoopSandboxSetup.Role.NONE, setup.roleOf(null));
    }

    @Test
    void anArenaWithOnePilotOrNoIdIsNotValid() {
        assertFalse(new CoopSandboxSetup("", "host", "guest", "", 1f, 1f).isValid());
        assertFalse(new CoopSandboxSetup("a", "host", "host", "", 1f, 1f).isValid());
        assertFalse(new CoopSandboxSetup("a", "", "guest", "", 1f, 1f).isValid());
    }

    @Test
    void aBadMapSizeFallsBackToTheEngineDefault() {
        CoopSandboxSetup setup = new CoopSandboxSetup("a", "host", "guest", "", -1f,
                Float.NaN);
        assertEquals(CoopSandboxSetup.DEFAULT_MAP_SIZE, setup.mapWidth());
        assertEquals(CoopSandboxSetup.DEFAULT_MAP_SIZE, setup.mapHeight());
    }

    @Test
    void theInitGroupRoundTripsThroughThePipeDelimitedForm() {
        CoopSandboxSetup setup = new CoopSandboxSetup("arena|1", "host", "guest", "wolf_Standard",
                14_000f, 12_000f);
        String encoded = setup.encode();
        assertTrue(encoded.startsWith("SBX|"));
        List<String> fields = coop.campaign.CoopDelimited.split(encoded);
        CoopSandboxSetup decoded = CoopSandboxSetup.decode(fields, 0);
        assertNotNull(decoded);
        assertEquals("arena|1", decoded.arenaId());
        assertEquals(14_000f, decoded.mapWidth());
        assertEquals(12_000f, decoded.mapHeight());
    }

    @Test
    void aMissingOrForeignMarkerDecodesToNull() {
        assertNull(CoopSandboxSetup.decode(List.of("PVP", "a", "b", "c", "d", "1", "2"), 0));
        assertNull(CoopSandboxSetup.decode(List.of("SBX", "a"), 0));
        assertNull(CoopSandboxSetup.decode(null, 0));
    }
}
