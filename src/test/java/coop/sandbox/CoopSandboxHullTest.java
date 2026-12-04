package coop.sandbox;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11: the hull record and its picker order. */
class CoopSandboxHullTest {

    private static CoopSandboxHull hull(String id, String name, String designation,
                                        CoopSandboxHull.Size size, String faction) {
        return new CoopSandboxHull(id, name, designation, size, faction, 10, Set.of("combat"),
                false, false, false, false, false, 2);
    }

    @Test
    void aBlankRecordIsNormalisedRatherThanNull() {
        CoopSandboxHull value = new CoopSandboxHull(null, null, null, null, null, -5, null,
                false, false, false, false, false, -3);
        assertEquals("", value.hullId());
        assertEquals(CoopSandboxHull.Size.OTHER, value.size());
        assertEquals(0, value.fleetPoints());
        assertEquals(0, value.variantCount());
        assertTrue(value.tags().isEmpty());
        assertFalse(value.isSpawnable());
    }

    @Test
    void theEngineSizeNameMapsToThePickerBucket() {
        assertEquals(CoopSandboxHull.Size.FRIGATE, CoopSandboxHull.Size.of("FRIGATE"));
        assertEquals(CoopSandboxHull.Size.CAPITAL_SHIP, CoopSandboxHull.Size.of("capital_ship"));
        assertEquals(CoopSandboxHull.Size.OTHER, CoopSandboxHull.Size.of("weird"));
        assertEquals(CoopSandboxHull.Size.OTHER, CoopSandboxHull.Size.of(null));
    }

    @Test
    void aModuleIsNotSpawnableOnItsOwnButACivilianHullIs() {
        CoopSandboxHull module = new CoopSandboxHull("mod", "Module", "", CoopSandboxHull.Size.OTHER,
                "x", 1, Set.of(), false, true, false, false, false, 0);
        assertFalse(module.isSpawnable());
        assertTrue(hull("buffalo", "Buffalo", "Frigate", CoopSandboxHull.Size.FRIGATE, "hegemony")
                .isSpawnable());
    }

    @Test
    void theLabelAddsTheClassLineOnlyWhenItAddsSomething() {
        assertEquals("Wolf (Frigate)", hull("wolf", "Wolf", "Frigate",
                CoopSandboxHull.Size.FRIGATE, "hegemony").label());
        assertEquals("Wolf", hull("wolf", "Wolf", "Wolf", CoopSandboxHull.Size.FRIGATE,
                "hegemony").label());
        assertEquals("wolf", hull("wolf", "", "", CoopSandboxHull.Size.FRIGATE, "").label());
    }

    @Test
    void everyWhitespaceSeparatedWordHasToMatch() {
        CoopSandboxHull wolf = hull("wolf", "Wolf", "Frigate", CoopSandboxHull.Size.FRIGATE,
                "hegemony");
        assertTrue(wolf.matches(""));
        assertTrue(wolf.matches("wolf"));
        assertTrue(wolf.matches("HEG frigate"));
        assertTrue(wolf.matches("wolf hegemony"));
        assertFalse(wolf.matches("wolf pirate"));
    }

    @Test
    void theSortIsSizeThenNameThenId() {
        CoopSandboxHull frigate = hull("wolf", "Wolf", "", CoopSandboxHull.Size.FRIGATE, "");
        CoopSandboxHull capital = hull("onslaught", "Onslaught", "",
                CoopSandboxHull.Size.CAPITAL_SHIP, "");
        CoopSandboxHull anotherFrigate = hull("lasher", "Lasher", "",
                CoopSandboxHull.Size.FRIGATE, "");
        List<CoopSandboxHull> sorted = new java.util.ArrayList<>(List.of(capital, frigate,
                anotherFrigate));
        sorted.sort(CoopSandboxHull::compare);
        assertEquals(List.of("lasher", "wolf", "onslaught"),
                sorted.stream().map(CoopSandboxHull::hullId).toList());
    }
}
