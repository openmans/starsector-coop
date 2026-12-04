package coop.sandbox;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11.2: the eight feature presets and the wave templates. */
class CoopSandboxPresetsTest {

    @Test
    void thereAreExactlyTheEightFeaturePresetsInPanelOrder() {
        List<String> ids = CoopSandboxPresets.presetIds();
        assertEquals(List.of("shield", "missiles", "beams", "fighters", "station", "swap",
                "groups", "phase"), ids);
        assertEquals(8, CoopSandboxPresets.presets().size());
    }

    @Test
    void everyPresetHasAnIdALabelAHintAndAtLeastTwoHulls() {
        Set<String> ids = new HashSet<>();
        for (CoopSandboxPresets.Blueprint preset : CoopSandboxPresets.presets()) {
            assertFalse(preset.id().isEmpty());
            assertTrue(ids.add(preset.id()), "duplicate preset id " + preset.id());
            assertFalse(preset.label().isEmpty());
            assertFalse(preset.hint().isEmpty());
            assertTrue(preset.size() >= 2, preset.id() + " has too few hulls");
            for (CoopSandboxPresets.Part part : preset.parts()) {
                assertFalse(part.hullId().isEmpty(), preset.id() + " has a hull with no id");
                assertTrue(part.dx() >= -1500f && part.dx() <= 1500f);
                assertTrue(part.dy() >= -1500f && part.dy() <= 1500f);
            }
        }
    }

    @Test
    void sevenOfTheEightHandSomethingToShootAt() {
        int withEnemy = 0;
        for (CoopSandboxPresets.Blueprint preset : CoopSandboxPresets.presets()) {
            if (preset.enemyCount() > 0) {
                withEnemy++;
            }
        }
        // The ship-swap preset is the one with no enemy: it is about the X key, not about damage.
        assertEquals(7, withEnemy);
        assertEquals(0, CoopSandboxPresets.presetById("swap").enemyCount());
        assertEquals(2, CoopSandboxPresets.presetById("swap").allyCount());
    }

    @Test
    void theShieldPresetShowsBothASectorAndAFullTurn() {
        CoopSandboxPresets.Blueprint shield = CoopSandboxPresets.presetById("shield");
        assertNotNull(shield);
        boolean sector = false;
        boolean full = false;
        for (CoopSandboxPresets.Part part : shield.parts()) {
            if (part.shield() == CoopSandboxPresets.ShieldShape.FRONT_SECTOR) {
                sector = true;
                assertTrue(part.shieldArc() > 0f && part.shieldArc() < 360f);
            }
            if (part.shield() == CoopSandboxPresets.ShieldShape.OMNI_FULL) {
                full = true;
                assertEquals(360f, part.shieldArc());
            }
        }
        assertTrue(sector, "a sector shield must be on the field");
        assertTrue(full, "a full-turn shield must be on the field");
    }

    @Test
    void thePhasePresetStartsWithAPhasedHull() {
        CoopSandboxPresets.Blueprint phase = CoopSandboxPresets.presetById("phase");
        assertNotNull(phase);
        boolean phased = false;
        for (CoopSandboxPresets.Part part : phase.parts()) {
            phased |= part.phased();
        }
        assertTrue(phased);
    }

    @Test
    void theStationPresetAsksForAStationHullAndATarget() {
        CoopSandboxPresets.Blueprint station = CoopSandboxPresets.presetById("station");
        assertNotNull(station);
        boolean stationHull = false;
        for (CoopSandboxPresets.Part part : station.parts()) {
            if (part.hullId().startsWith("station")) {
                stationHull = true;
            }
        }
        assertTrue(stationHull);
        assertTrue(station.enemyCount() >= 1);
    }

    @Test
    void aPresetIdIsCaseInsensitiveAndUnknownIdsAreNull() {
        assertNotNull(CoopSandboxPresets.presetById("  SHIELD "));
        assertNull(CoopSandboxPresets.presetById("nope"));
        assertNull(CoopSandboxPresets.presetById(""));
        assertNull(CoopSandboxPresets.presetById(null));
    }

    @Test
    void theWaveTemplatesAreEnemyOnlyAndCycle() {
        assertEquals(3, CoopSandboxPresets.waves().size());
        assertEquals("3 enemy frigates", CoopSandboxPresets.waveById("frigates3").label());
        for (CoopSandboxPresets.Blueprint wave : CoopSandboxPresets.waves()) {
            assertEquals(wave.size(), wave.enemyCount(), wave.id() + " must be enemy-only");
            assertFalse(wave.parts().isEmpty());
        }
        assertEquals("destroyers2", CoopSandboxPresets.nextWaveId("frigates3"));
        assertEquals("mixed", CoopSandboxPresets.nextWaveId("destroyers2"));
        assertEquals("frigates3", CoopSandboxPresets.nextWaveId("mixed"));
        assertEquals("frigates3", CoopSandboxPresets.nextWaveId("unknown"));
        assertNotNull(CoopSandboxPresets.waveById("mixed"));
    }

    @Test
    void aShipsSummaryNamesTheSideCounts() {
        CoopSandboxPresets.Blueprint preset = CoopSandboxPresets.presetById("groups");
        assertNotNull(preset);
        assertTrue(preset.summary().contains("2 ships"));
        assertTrue(preset.summary().contains("1 enemy"));
    }
}
