package coop.sandbox;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11: the size/faction/search filter and its button rings. */
class CoopSandboxFiltersTest {

    private static CoopSandboxHull hull(String id, String name, CoopSandboxHull.Size size,
                                        String faction) {
        return new CoopSandboxHull(id, name, "", size, faction, 5, Set.of(), false, false,
                false, false, false, 1);
    }

    private static CoopSandboxHull hidden(String id) {
        return new CoopSandboxHull(id, id, "", CoopSandboxHull.Size.FRIGATE, "hegemony", 1, Set.of(),
                false, false, false, false, true, 0);
    }

    private static CoopSandboxHull module(String id) {
        return new CoopSandboxHull(id, id, "", CoopSandboxHull.Size.OTHER, "hegemony", 1, Set.of(),
                false, true, false, false, false, 0);
    }

    private static CoopSandboxHull station(String id) {
        return new CoopSandboxHull(id, id, "", CoopSandboxHull.Size.OTHER, "hegemony", 1, Set.of(),
                true, false, false, false, false, 1);
    }

    private static final List<CoopSandboxHull> HULLS = List.of(
            hull("wolf", "Wolf", CoopSandboxHull.Size.FRIGATE, "hegemony"),
            hull("lasher", "Lasher", CoopSandboxHull.Size.FRIGATE, "pirates"),
            hull("enforcer", "Enforcer", CoopSandboxHull.Size.DESTROYER, "hegemony"),
            hull("onslaught", "Onslaught", CoopSandboxHull.Size.CAPITAL_SHIP, "hegemony"),
            hidden("secret"),
            module("module"),
            station("station"));

    @Test
    void theDefaultFilterOffersEverySpawnableHullButModulesAndHiddenOnes() {
        List<CoopSandboxHull> out = CoopSandboxFilters.any().apply(HULLS);
        List<String> ids = out.stream().map(CoopSandboxHull::hullId).toList();
        assertEquals(List.of("lasher", "wolf", "enforcer", "onslaught", "station"), ids);
    }

    @Test
    void aSizeFilterKeepsOnlyThatBucket() {
        List<CoopSandboxHull> out = CoopSandboxFilters.any()
                .withSize(CoopSandboxHull.Size.FRIGATE).apply(HULLS);
        assertEquals(List.of("lasher", "wolf"),
                out.stream().map(CoopSandboxHull::hullId).toList());
    }

    @Test
    void aFactionFilterIsCaseInsensitive() {
        List<CoopSandboxHull> out = CoopSandboxFilters.any().withFaction("HEGEMONY").apply(HULLS);
        assertEquals(List.of("wolf", "enforcer", "onslaught", "station"),
                out.stream().map(CoopSandboxHull::hullId).toList());
    }

    @Test
    void aQueryMatchesEveryWordAgainstIdNameAndFaction() {
        List<CoopSandboxHull> out = CoopSandboxFilters.any().withQuery("heg cruiser").apply(HULLS);
        assertTrue(out.isEmpty(), "no hegemony cruiser is in the fixture");
        assertEquals(1, CoopSandboxFilters.any().withQuery("heg capital").apply(HULLS).size());
    }

    @Test
    void hiddenHullsAndModulesCanBeOptedBackIn() {
        CoopSandboxFilters all = new CoopSandboxFilters("", null, "", true, true, true, true);
        assertEquals(7, all.apply(HULLS).size());
    }

    @Test
    void theFactionRingListsDistinctKeysAndCyclesThroughAll() {
        assertEquals(List.of("hegemony", "pirates"), CoopSandboxFilters.factions(HULLS));
        assertEquals("hegemony", CoopSandboxFilters.nextFaction("", List.of("hegemony", "pirates")));
        assertEquals("pirates", CoopSandboxFilters.nextFaction("hegemony",
                List.of("hegemony", "pirates")));
        assertEquals("", CoopSandboxFilters.nextFaction("pirates",
                List.of("hegemony", "pirates")));
        assertEquals("", CoopSandboxFilters.nextFaction("gone",
                List.of("hegemony", "pirates")));
    }

    @Test
    void theSizeRingEndsInAllAndWrapsBackToTheSmallest() {
        assertEquals(CoopSandboxHull.Size.FIGHTER, CoopSandboxFilters.nextSize(null));
        assertEquals(CoopSandboxHull.Size.FRIGATE,
                CoopSandboxFilters.nextSize(CoopSandboxHull.Size.FIGHTER));
        assertNull(CoopSandboxFilters.nextSize(CoopSandboxHull.Size.OTHER));
    }

    @Test
    void theButtonLabelsSayAllWhenNothingIsFiltered() {
        assertEquals("All", CoopSandboxFilters.any().sizeLabel());
        assertEquals("All", CoopSandboxFilters.any().factionLabel());
        assertEquals("Frigate", CoopSandboxFilters.any()
                .withSize(CoopSandboxHull.Size.FRIGATE).sizeLabel());
        assertEquals("Hegemony", CoopSandboxFilters.any().withFaction("hegemony").factionLabel());
    }

    @Test
    void nullListsAreEmptyRatherThanACrash() {
        assertTrue(CoopSandboxFilters.any().apply(null).isEmpty());
        assertTrue(CoopSandboxFilters.factions(null).isEmpty());
        assertFalse(CoopSandboxFilters.any().accepts(null));
    }
}
