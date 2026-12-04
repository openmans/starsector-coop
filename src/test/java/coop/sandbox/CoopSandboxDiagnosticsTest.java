package coop.sandbox;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11.2: the session counters, the hit/group watchers and the verbose switch. */
class CoopSandboxDiagnosticsTest {

    @Test
    void everyCounterCanBeIncrementedAndReadBack() {
        CoopSandboxDiagnostics diagnostics = new CoopSandboxDiagnostics();
        diagnostics.noteSpawn();
        diagnostics.noteSpawn();
        diagnostics.noteFit();
        diagnostics.noteRemoval();
        diagnostics.noteSeat(false);
        diagnostics.noteSeat(true);
        diagnostics.noteTeamFlip();
        diagnostics.noteAiToggle();
        diagnostics.notePresets(2);
        diagnostics.noteWaves(3);
        diagnostics.noteKill();
        diagnostics.noteTeleport();
        diagnostics.noteClone();
        diagnostics.noteFreeze();
        diagnostics.noteInvuln();
        diagnostics.noteTimeChange();
        diagnostics.notePause();
        diagnostics.noteSnapshot(4);
        diagnostics.noteSnapshot(6);
        diagnostics.noteProjectiles(12);
        CoopSandboxDiagnostics.Counters counters = diagnostics.counters();
        assertEquals(2, counters.spawns());
        assertEquals(1, counters.fits());
        assertEquals(1, counters.removals());
        assertEquals(2, counters.seats());
        assertEquals(1, counters.shipSwitches());
        assertEquals(1, counters.teamFlips());
        assertEquals(1, counters.aiToggles());
        assertEquals(2, counters.presets());
        assertEquals(3, counters.waves());
        assertEquals(1, counters.kills());
        assertEquals(1, counters.teleports());
        assertEquals(1, counters.clones());
        assertEquals(1, counters.freezes());
        assertEquals(1, counters.invulns());
        assertEquals(1, counters.timeChanges());
        assertEquals(1, counters.pauses());
        assertEquals(2, counters.snapshots());
        assertEquals(10, counters.samples());
        assertEquals(12, counters.projectiles());
        assertEquals(12, counters.peakProjectiles());
    }

    @Test
    void aNullOrNegativeIncrementIsIgnored() {
        CoopSandboxDiagnostics diagnostics = new CoopSandboxDiagnostics();
        diagnostics.notePresets(0);
        diagnostics.notePresets(-3);
        diagnostics.noteWaves(-1);
        assertEquals(0, diagnostics.counters().presets());
        assertEquals(0, diagnostics.counters().waves());
    }

    @Test
    void theProjectilePeakKeepsTheHighWaterMark() {
        CoopSandboxDiagnostics diagnostics = new CoopSandboxDiagnostics();
        diagnostics.noteProjectiles(3);
        diagnostics.noteProjectiles(40);
        diagnostics.noteProjectiles(2);
        assertEquals(2, diagnostics.counters().projectiles());
        assertEquals(40, diagnostics.counters().peakProjectiles());
    }

    @Test
    void aHitIsAnObservedDropInHitpointsAndTheFirstLookIsNotAHit() {
        CoopSandboxDiagnostics diagnostics = new CoopSandboxDiagnostics();
        assertFalse(diagnostics.noteHitpoints(11, 500f), "the first look is the baseline");
        assertFalse(diagnostics.noteHitpoints(11, 500f), "no change is not a hit");
        assertTrue(diagnostics.noteHitpoints(11, 480f));
        assertEquals(1, diagnostics.counters().hits());
        assertFalse(diagnostics.noteHitpoints(11, 700f), "healing is not a hit");
        assertFalse(diagnostics.noteHitpoints(0, 10f), "a hull without a net id cannot be watched");
        diagnostics.forgetHull(11);
        assertFalse(diagnostics.noteHitpoints(11, 400f), "a forgotten hull starts over");
        assertEquals(1, diagnostics.counters().hits());
    }

    @Test
    void aGroupChangeIsAChangeOfSignatureAndTheFirstLookIsNotOne() {
        CoopSandboxDiagnostics diagnostics = new CoopSandboxDiagnostics();
        assertFalse(diagnostics.noteGroups(11, "5|ws1=autocannon"));
        assertFalse(diagnostics.noteGroups(11, "5|ws1=autocannon"));
        assertTrue(diagnostics.noteGroups(11, "3|ws1=autocannon"));
        assertEquals(1, diagnostics.counters().groupChanges());
        assertFalse(diagnostics.noteGroups(11, ""));
        assertFalse(diagnostics.noteGroups(0, "x"));
    }

    @Test
    void theCountersRoundTripThroughTheirWireForm() {
        CoopSandboxDiagnostics.Counters counters = new CoopSandboxDiagnostics.Counters(
                1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22);
        CoopSandboxDiagnostics.Counters decoded = CoopSandboxDiagnostics.Counters.decode(
                counters.encode());
        assertEquals(counters, decoded);
        assertEquals(CoopSandboxDiagnostics.Counters.NONE,
                CoopSandboxDiagnostics.Counters.decode(null));
        assertEquals(CoopSandboxDiagnostics.Counters.NONE,
                CoopSandboxDiagnostics.Counters.decode("  "));
        // A shorter frame decodes what it has instead of failing the whole snapshot.
        CoopSandboxDiagnostics.Counters shortFrame = CoopSandboxDiagnostics.Counters.decode(
                "1,2,3");
        assertEquals(1, shortFrame.spawns());
        assertEquals(3, shortFrame.removals());
        assertEquals(0, shortFrame.hits());
        // A malformed number is zero, not an exception in the middle of a battle frame.
        assertEquals(0, CoopSandboxDiagnostics.Counters.decode("x,2").spawns());
    }

    @Test
    void resettingForANewArenaClearsCountersAndWatchersButNotTheVerboseSwitch() {
        CoopSandboxDiagnostics diagnostics = new CoopSandboxDiagnostics();
        diagnostics.setVerbose(true);
        diagnostics.noteSpawn();
        diagnostics.noteHitpoints(11, 100f);
        diagnostics.noteHitpoints(11, 50f);
        diagnostics.resetCounters();
        assertEquals(CoopSandboxDiagnostics.Counters.NONE, diagnostics.counters());
        assertFalse(diagnostics.noteHitpoints(11, 40f), "the watcher was forgotten too");
        assertTrue(diagnostics.verbose(), "the session's verbose switch outlives one arena");
        diagnostics.setVerbose(false);
        assertFalse(diagnostics.verbose());
    }

    @Test
    void thePanelShowsTwoShortLinesAndTheReportQuotesTheSameNumbers() {
        CoopSandboxDiagnostics diagnostics = new CoopSandboxDiagnostics();
        diagnostics.noteSpawn();
        diagnostics.noteHitpoints(1, 100f);
        diagnostics.noteHitpoints(1, 60f);
        diagnostics.noteProjectiles(7);
        List<String> panel = diagnostics.panelLines();
        assertEquals(2, panel.size());
        assertTrue(panel.get(0).contains("spawns 1"));
        assertTrue(panel.get(1).contains("hits 1"));
        List<String> report = diagnostics.reportLines();
        assertTrue(report.size() >= 4);
        assertTrue(report.get(0).contains("spawns=1"));
        assertTrue(report.get(2).contains("hits=1"));
        assertTrue(report.get(3).contains("verbose log: off"));
    }

    @Test
    void theVerboseLineNamesTheStatusTheCountersAndEachHull() {
        CoopSandboxDiagnostics diagnostics = new CoopSandboxDiagnostics();
        diagnostics.noteSpawn();
        CoopSandboxShip ship = new CoopSandboxShip(1L, 11, "wolf", "", "Wolf #1", 0, true, "",
                "host", 1_000L, false, true);
        Map<Integer, String> states = new LinkedHashMap<>();
        states.put(11, "hp=80% flux=12% cr=70%");
        String line = diagnostics.verboseLine("ready", List.of(ship), states);
        assertTrue(line.contains("ready"));
        assertTrue(line.contains("spawns 1"));
        assertTrue(line.contains("#11 Wolf #1"));
        assertTrue(line.contains("hp=80%"));
        assertTrue(diagnostics.verboseBanner().contains("verbose"));
        assertNotEquals("", diagnostics.verboseLine("", List.of(), Map.of()));
    }
}
