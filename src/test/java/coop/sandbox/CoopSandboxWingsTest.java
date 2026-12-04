package coop.sandbox;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11.2: which fighter wings a launch bay may take. */
class CoopSandboxWingsTest {

    private static CoopSandboxWings.Bay bay(String slot, String size) {
        return new CoopSandboxWings.Bay(slot, size, CoopSandboxWings.LAUNCH_BAY);
    }

    private static CoopSandboxWings.Choice wing(String id, String size) {
        return new CoopSandboxWings.Choice(id, id + " wing", "Interceptor", size, false);
    }

    @Test
    void anyFighterFitsAnyLaunchBaySize() {
        CoopSandboxWings.Bay medium = bay("WS 010", "MEDIUM");
        assertTrue(CoopSandboxWings.fits(medium, wing("talon", CoopSandboxWings.FIGHTER)));
        assertTrue(CoopSandboxWings.fits(bay("WS 011", "LARGE"),
                wing("broadsword", CoopSandboxWings.FIGHTER)));
    }

    @Test
    void aWeaponMountIsNotABayAndANonFighterIsNotAWing() {
        CoopSandboxWings.Bay gun = new CoopSandboxWings.Bay("WS1", "SMALL", "BALLISTIC");
        assertFalse(CoopSandboxWings.fits(gun, wing("talon", CoopSandboxWings.FIGHTER)));
        assertFalse(CoopSandboxWings.fits(bay("WS2", "MEDIUM"),
                wing("destroyer", "DESTROYER")));
        assertFalse(CoopSandboxWings.fits(null, wing("talon", CoopSandboxWings.FIGHTER)));
        assertFalse(CoopSandboxWings.fits(bay("WS2", "MEDIUM"), null));
    }

    @Test
    void hiddenWingsAndBrokenWingsAreNotOffered() {
        CoopSandboxWings.Bay carrier = bay("WS3", "LARGE");
        CoopSandboxWings.Choice hidden = new CoopSandboxWings.Choice("secret", "Secret", "Fighter",
                CoopSandboxWings.FIGHTER, true);
        CoopSandboxWings.Choice broken = new CoopSandboxWings.Choice("broken", "Broken", "",
                "", false);
        assertFalse(CoopSandboxWings.fits(carrier, hidden));
        assertFalse(CoopSandboxWings.fits(carrier, broken));
    }

    @Test
    void compatibleKeepsOnlyFittingWingsAndSortsThemByName() {
        CoopSandboxWings.Bay carrier = bay("WS4", "MEDIUM");
        List<CoopSandboxWings.Choice> all = List.of(
                new CoopSandboxWings.Choice("wasp", "Wasp", "Interceptor",
                        CoopSandboxWings.FIGHTER, false),
                new CoopSandboxWings.Choice("talon", "Talon", "Fighter",
                        CoopSandboxWings.FIGHTER, false),
                new CoopSandboxWings.Choice("hull", "Not a wing", "", "CRUISER", false));
        List<CoopSandboxWings.Choice> out = CoopSandboxWings.compatible(carrier, all);
        assertEquals(2, out.size());
        assertEquals("talon", out.get(0).wingId());
        assertEquals("wasp", out.get(1).wingId());
        assertTrue(out.get(0).label().contains("fighter"));
    }

    @Test
    void aBayDescribesItselfWithItsSize() {
        assertEquals("WS 010 [medium bay]", bay("WS 010", "MEDIUM").describe());
        assertEquals("WS1 [? bay]", bay("WS1", "").describe());
    }
}
