package coop.pvp;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R5: one verdict, two screens - and the words each of them shows. */
class CoopPvpResultTest {

    private static final CoopPvpSetup SETUP =
            CoopPvpSetup.create("arena-1", "host", "guest-1", "h", "w");

    @Test
    void aHostWinReadsAsVictoryToTheHostAndDefeatToTheGuest() {
        CoopPvpResult result = new CoopPvpResult(SETUP.hostTeam(), "last_ship", 42L);
        assertEquals(CoopPvpOutcome.VICTORY, result.outcomeFor(SETUP.hostTeam()));
        assertEquals(CoopPvpOutcome.DEFEAT, result.outcomeFor(SETUP.guestTeam()));
        assertFalse(result.isDraw());
        assertEquals("Победа", CoopPvpResultText.headline(result.outcomeFor(SETUP.hostTeam()), true));
        assertEquals("Defeat", CoopPvpResultText.headline(result.outcomeFor(SETUP.guestTeam()), false));
    }

    @Test
    void aDrawReadsAsADrawOnBothScreens() {
        CoopPvpResult result = CoopPvpResult.draw("time_limit", 300L);
        assertTrue(result.isDraw());
        assertEquals(CoopPvpOutcome.DRAW, result.outcomeFor(SETUP.hostTeam()));
        assertEquals(CoopPvpOutcome.DRAW, result.outcomeFor(SETUP.guestTeam()));
        assertEquals("Ничья", CoopPvpResultText.headline(CoopPvpOutcome.DRAW, true));
    }

    @Test
    void aFinishedMatchBecomesTheVerdictOfItsWinner() {
        CoopPvpMatch match = new CoopPvpMatch(60_000L, 1_000L, 10_000L);
        match.observe(1, 1, 5_000L);
        match.observe(0, 1, 7_000L);
        CoopPvpResult result = CoopPvpResult.of(match, SETUP, 7_000L);
        assertEquals(SETUP.guestTeam(), result.winnerTeam());
        assertEquals("last_ship", result.reason());
        assertEquals(2L, result.elapsedSeconds());
        assertEquals(CoopPvpOutcome.DEFEAT, result.outcomeFor(SETUP.hostTeam()));
    }

    @Test
    void anUnfinishedMatchIsNotSilentlyCalledADraw() {
        CoopPvpResult result = CoopPvpResult.of(new CoopPvpMatch(60_000L), SETUP, 0L);
        assertTrue(result.isDraw());
        assertEquals("unfinished", result.reason());
    }

    @Test
    void everyReasonHasItsOwnSentence() {
        for (String reason : new String[]{"last_ship", "mutual_annihilation", "time_limit",
                "missing_side", "no_ships", "unfinished"}) {
            String en = CoopPvpResultText.reasonLine(reason, false);
            String ru = CoopPvpResultText.reasonLine(reason, true);
            assertFalse(en.isBlank(), reason);
            assertFalse(ru.isBlank(), reason);
            assertFalse(en.equals(ru), "the two languages must actually differ for " + reason);
        }
        assertEquals("Reason: something_new.", CoopPvpResultText.reasonLine("something_new", false));
        assertEquals("Бой окончен.", CoopPvpResultText.reasonLine("", true));
    }

    @Test
    void theDurationLineWrapsAtAMinute() {
        assertEquals("Duration: 0:07", CoopPvpResultText.elapsed(7L, false));
        assertEquals("Duration: 2:07", CoopPvpResultText.elapsed(127L, false));
        assertEquals("Длительность: 1:00", CoopPvpResultText.elapsed(60L, true));
    }

    @Test
    void theExitHintSaysThereAreNoConsequences() {
        assertTrue(CoopPvpResultText.exitHint(false).contains("no consequences"));
        assertTrue(CoopPvpResultText.exitHint(true).contains("без последствий"));
    }

    @Test
    void aResultForAnUnknownTeamReadsAsADraw() {
        assertEquals(CoopPvpOutcome.DRAW,
                new CoopPvpResult(0, "last_ship", 1L).outcomeFor(CoopPvpSetup.TEAM_UNKNOWN));
    }

    @Test
    void describeNamesTheWinnerAndTheReason() {
        assertEquals("winner=0 reason=last_ship 42s",
                new CoopPvpResult(0, "last_ship", 42L).describe());
        assertEquals("winner=draw reason=time_limit 300s",
                CoopPvpResult.draw("time_limit", 300L).describe());
    }
}
