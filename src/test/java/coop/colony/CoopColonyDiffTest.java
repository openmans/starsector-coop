package coop.colony;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R10.3/R10.6: the transition a management report describes, and which changes need consent. */
class CoopColonyDiffTest {

    private static CoopColonyManagement.IndustryState industry(String id,
                                                               CoopColonyManagement.BuildState state,
                                                               String upgradeId, String aiCore) {
        return new CoopColonyManagement.IndustryState(id, aiCore, false, state,
                upgradeId == null ? "" : upgradeId, "", "");
    }

    private static CoopColonyManagement.State state(
            List<CoopColonyManagement.IndustryState> industries) {
        return new CoopColonyManagement.State("host:1", "market_eos", "host", false, false,
                false, false, industries, List.of());
    }

    @Test
    void aBuildStartingAndFinishingAreReported() {
        CoopColonyManagement.State before = state(List.of(
                industry("mining", CoopColonyManagement.BuildState.NONE, "", "")));
        CoopColonyManagement.State building = state(List.of(
                industry("mining", CoopColonyManagement.BuildState.BUILDING, "", "")));

        List<CoopColonyDiff.Change> start = CoopColonyDiff.between(before, building);
        List<CoopColonyDiff.Change> finish = CoopColonyDiff.between(building, before);

        assertEquals(CoopColonyDiff.Kind.BUILD_STARTED, start.get(0).kind());
        assertEquals("construction started: mining", start.get(0).describe());
        assertEquals(CoopColonyDiff.Kind.BUILD_FINISHED, finish.get(0).kind());
    }

    @Test
    void aFinishedUpgradeIsOneEventNotAReplacement() {
        CoopColonyManagement.State before = state(List.of(
                industry("heavyindustry", CoopColonyManagement.BuildState.UPGRADING,
                        "orbitalworks", "")));
        CoopColonyManagement.State after = state(List.of(
                industry("orbitalworks", CoopColonyManagement.BuildState.NONE, "", "")));

        List<CoopColonyDiff.Change> changes = CoopColonyDiff.between(before, after);

        assertEquals(1, changes.size());
        assertEquals(CoopColonyDiff.Kind.UPGRADE_FINISHED, changes.get(0).kind());
        assertEquals("orbitalworks", changes.get(0).subject());
    }

    @Test
    void aStationUpgradeIsItsOwnKind() {
        CoopColonyManagement.State before = state(List.of(
                industry("orbitalstation", CoopColonyManagement.BuildState.UPGRADING,
                        "battlestation", "")));
        CoopColonyManagement.State after = state(List.of(
                industry("battlestation", CoopColonyManagement.BuildState.NONE, "", "")));

        List<CoopColonyDiff.Change> changes = CoopColonyDiff.between(before, after);

        assertEquals(1, changes.size());
        assertEquals(CoopColonyDiff.Kind.STATION_UPGRADED, changes.get(0).kind());
        assertEquals("battlestation", changes.get(0).subject());
        assertTrue(CoopColonyDiff.isStation("battlestation"));
        assertTrue(CoopColonyDiff.isStation("starfortress_high"));
        assertFalse(CoopColonyDiff.isStation("heavyindustry"));
    }

    @Test
    void removingAnIndustryIsDestructive() {
        CoopColonyManagement.State before = state(List.of(
                industry("heavyindustry", CoopColonyManagement.BuildState.NONE, "", "")));
        CoopColonyManagement.State after = state(List.of());

        List<CoopColonyDiff.Change> changes = CoopColonyDiff.between(before, after);

        assertEquals(CoopColonyDiff.Kind.INDUSTRY_REMOVED, changes.get(0).kind());
        assertTrue(changes.get(0).destructive());
        assertTrue(CoopColonyDiff.destructive(changes));
        assertNotNull(CoopColonyDiff.firstDestructive(changes));
    }

    @Test
    void pullingAnAiCoreIsDestructiveAndInstallingOneIsNot() {
        CoopColonyManagement.State withCore = state(List.of(
                industry("mining", CoopColonyManagement.BuildState.NONE, "", "alpha_core")));
        CoopColonyManagement.State withoutCore = state(List.of(
                industry("mining", CoopColonyManagement.BuildState.NONE, "", "")));

        List<CoopColonyDiff.Change> removed = CoopColonyDiff.between(withCore, withoutCore);
        List<CoopColonyDiff.Change> installed = CoopColonyDiff.between(withoutCore, withCore);

        assertEquals(CoopColonyDiff.Kind.AI_CORE_REMOVED, removed.get(0).kind());
        assertTrue(CoopColonyDiff.destructive(removed));
        assertEquals(CoopColonyDiff.Kind.AI_CORE_SET, installed.get(0).kind());
        assertFalse(CoopColonyDiff.destructive(installed));
    }

    @Test
    void addingAndCancellingAQueueEntryCarriesThePrice() {
        CoopColonyManagement.State empty = state(List.of());
        CoopColonyManagement.State queued = new CoopColonyManagement.State("host:2",
                "market_eos", "host", false, false, false, false, List.of(),
                List.of(new CoopColonyManagement.QueueItem("mining", 60_000)));

        List<CoopColonyDiff.Change> added = CoopColonyDiff.between(empty, queued);
        List<CoopColonyDiff.Change> cancelled = CoopColonyDiff.between(queued, empty);

        assertEquals(CoopColonyDiff.Kind.QUEUE_ADDED, added.get(0).kind());
        assertEquals("60000", added.get(0).detail());
        assertFalse(added.get(0).destructive(), "a queue entry is refundable, not destructive");
        assertEquals(CoopColonyDiff.Kind.QUEUE_REMOVED, cancelled.get(0).kind());
    }

    @Test
    void aGovernorChangeIsAChange() {
        CoopColonyManagement.State before = state(List.of());
        CoopColonyManagement.State after = before.withGovernor(
                new CoopColonyGovernance.Governor("guest", "Guest", true));

        List<CoopColonyDiff.Change> changes = CoopColonyDiff.between(before, after);

        assertEquals(CoopColonyDiff.Kind.GOVERNOR_CHANGED, changes.get(0).kind());
        assertEquals("Guest", changes.get(0).subject());
        assertEquals("shared", changes.get(0).detail());
    }

    @Test
    void noChangeProducesNoLines() {
        CoopColonyManagement.State state = state(List.of(
                industry("mining", CoopColonyManagement.BuildState.NONE, "", "")));

        assertTrue(CoopColonyDiff.between(state, state).isEmpty());
        assertEquals("", CoopColonyDiff.summary(List.of()));
        assertNull(CoopColonyDiff.firstDestructive(List.of()));
    }

    @Test
    void theSummaryReadsAsOneLine() {
        CoopColonyManagement.State before = state(List.of(
                industry("mining", CoopColonyManagement.BuildState.NONE, "", "")));
        CoopColonyManagement.State after = state(List.of(
                industry("mining", CoopColonyManagement.BuildState.BUILDING, "", ""),
                industry("farming", CoopColonyManagement.BuildState.NONE, "", "")));

        String summary = CoopColonyDiff.summary(CoopColonyDiff.between(before, after));

        assertTrue(summary.contains("construction started: mining"));
        assertTrue(summary.contains("industry added: farming"));
    }
}
