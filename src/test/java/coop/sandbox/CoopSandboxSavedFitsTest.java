package coop.sandbox;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11.2: the sandbox's own saved-fit list, its names and collisions. */
class CoopSandboxSavedFitsTest {

    private static CoopSandboxFit fit(String weapon) {
        return CoopSandboxFit.empty().withWeapon("WS1", weapon);
    }

    @Test
    void aBlankNameBecomesTheHullNameAndTheFitAndIdsArePrefixed() {
        CoopSandboxSavedFits saved = new CoopSandboxSavedFits();
        CoopSandboxSavedFits.Saved entry = saved.save("wolf", " ", fit("autocannon"));
        assertNotNull(entry);
        assertEquals("wolf fit", entry.name());
        assertEquals("wolf", entry.hullId());
        assertTrue(entry.id().startsWith(CoopSandboxSavedFits.ID_PREFIX));
        assertTrue(CoopSandboxSavedFits.isSavedId(entry.id()));
        assertEquals(1, saved.size());
    }

    @Test
    void repeatedNamesOnTheSameHullAreNumberedButOtherHullsKeepTheirOwnNames() {
        CoopSandboxSavedFits saved = new CoopSandboxSavedFits();
        saved.save("wolf", "Knife", fit("autocannon"));
        CoopSandboxSavedFits.Saved second = saved.save("wolf", "Knife", fit("heavymortar"));
        CoopSandboxSavedFits.Saved third = saved.save("wolf", "knife", fit("lightmg"));
        assertEquals("Knife", saved.list("wolf").get(0).name());
        assertEquals("Knife 2", second.name());
        assertEquals("knife 3", third.name());
        assertEquals("Knife", saved.save("hound", "Knife", fit("autocannon")).name());
    }

    @Test
    void savedFitsArePerHullAndFindableById() {
        CoopSandboxSavedFits saved = new CoopSandboxSavedFits();
        CoopSandboxSavedFits.Saved wolf = saved.save("wolf", "Knife", fit("autocannon"));
        saved.save("hound", "Bite", fit("heavymortar"));
        assertEquals(1, saved.list("wolf").size());
        assertEquals(2, saved.size());
        assertEquals("autocannon", saved.find("wolf", wolf.id()).fit().weaponOf("WS1"));
        assertNull(saved.find("hound", wolf.id()));
        assertNull(saved.find("", wolf.id()));
        assertNull(saved.save("", "x", fit("autocannon")));
    }

    @Test
    void removingAndClearingWorks() {
        CoopSandboxSavedFits saved = new CoopSandboxSavedFits();
        CoopSandboxSavedFits.Saved entry = saved.save("wolf", "Knife", fit("autocannon"));
        assertFalse(saved.remove("hound", entry.id()));
        assertTrue(saved.remove("wolf", entry.id()));
        assertTrue(saved.list("wolf").isEmpty());
        saved.save("wolf", "Knife", fit("autocannon"));
        saved.clear();
        assertEquals(0, saved.size());
        assertTrue(saved.list("wolf").isEmpty());
    }

    @Test
    void anIdThatIsNotPrefixedIsNotASavedFit() {
        assertFalse(CoopSandboxSavedFits.isSavedId("wolf_Standard"));
        assertFalse(CoopSandboxSavedFits.isSavedId(""));
        assertFalse(CoopSandboxSavedFits.isSavedId(null));
        assertTrue(CoopSandboxSavedFits.isSavedId(" sbx_saved_1 "));
    }

    @Test
    void theListIsACopyAndTheFitTravelsWithTheEntry() {
        CoopSandboxSavedFits saved = new CoopSandboxSavedFits();
        saved.save("wolf", "Knife", fit("autocannon"));
        List<CoopSandboxSavedFits.Saved> list = saved.list("wolf");
        assertEquals(1, list.size());
        assertEquals("autocannon", list.get(0).fit().weaponOf("WS1"));
        assertEquals("Knife", list.get(0).label());
    }
}
