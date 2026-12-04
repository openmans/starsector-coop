package coop.colony;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R10.4: the rows the Colonies page draws, without an engine. */
class CoopColonyBoardTest {

    @Test
    void playersInTheColonysSystemAreListed() {
        assertEquals("", CoopColonyBoard.playersHere("Corvus", "Corvus", "Aztlan"));
        assertTrue(CoopColonyBoard.playersHere("Corvus", "Corvus", "Corvus").contains(","));
        assertTrue(CoopColonyBoard.playersHere("Corvus", "Aztlan", "Corvus").length() > 0);
        assertFalse(CoopColonyBoard.playersHere("Corvus", "Aztlan", "Corvus").contains(","));
    }

    @Test
    void aClaimNamesThePlayerRatherThanTheId() {
        assertEquals("Host", CoopColonyBoard.ownerName("h", "h", "Host", "g", "Guest"));
        assertEquals("Guest", CoopColonyBoard.ownerName("g", "h", "Host", "g", "Guest"));
        assertEquals("", CoopColonyBoard.ownerName("", "h", "Host", "g", "Guest"));
        assertEquals("stranger", CoopColonyBoard.ownerName("stranger", "h", "Host", "g", "Guest"));
    }

    @Test
    void incomeIsGroupedWithItsPeriod() {
        assertEquals("12 500 / mo", CoopColonyBoard.incomeText(12_500L));
        assertEquals("-2 000 / mo", CoopColonyBoard.incomeText(-2_000L));
    }

    @Test
    void aRowKnowsWhetherItNeedsAnAnswer() {
        CoopColonyBoard.Row plain = new CoopColonyBoard.Row("market_eos", "Eos", "Corvus",
                "Host", true, false, 1_000L, "mining 60 d", "ground defences", "you",
                "", false, "", 5_000L, 3_000L, "", "", "corvus");
        CoopColonyBoard.Row pending = new CoopColonyBoard.Row("market_eos", "Eos", "Corvus",
                "Host", true, false, 1_000L, "", "", "", "", false, "demolish heavyindustry",
                0L, 0L, "Guest", "Host", "corvus");

        assertFalse(plain.hasVote());
        assertTrue(plain.hasQueue());
        assertTrue(plain.hasGovernor());
        assertTrue(pending.hasVote());
        assertTrue(pending.hasEditRequest());
        assertTrue(pending.hasDefenceClaim());
    }

    @Test
    void aRowWithoutANameFallsBackToItsId() {
        CoopColonyBoard.Row row = new CoopColonyBoard.Row("market_eos", "", "", "", false, false,
                0L, "", "", "", "", false, "", 0L, 0L, "", "", "");

        assertEquals("market_eos", row.name());
        assertFalse(row.hasGovernor());
    }

    @Test
    void sessionNotesAreAddedWithoutTouchingTheRest() {
        CoopColonyBoard.Row row = new CoopColonyBoard.Row("market_eos", "Eos", "Corvus",
                "Host", true, true, 1_000L, "mining 60 d", "station", "partner",
                "Host", false, "", 5_000L, 3_000L, "", "", "corvus");

        CoopColonyBoard.Row annotated = row.withSessionNotes("Guest", "Host");

        assertEquals("Eos", annotated.name());
        assertEquals(5_000L, annotated.ledgerLocal());
        assertTrue(annotated.shared());
        assertEquals("Guest", annotated.editRequest());
        assertEquals("Host", annotated.defenceClaim());
    }

    @Test
    void theQueueTextIsEmptyWhenThereIsNoQueue() {
        assertEquals("", CoopColonyBoard.queueText(null));
        assertEquals("", CoopColonyBoard.defenceText(null));
    }

    @Test
    void buildDaysTextNeverThrowsWithoutASettingsObject() {
        String text = CoopColonyBoard.buildDaysText("mining");
        assertTrue(text.endsWith(" d"), text);
    }

    @Test
    void rowsIsEmptyWithoutASector() {
        assertEquals(List.of(), CoopColonyBoard.rows("h", "Host", "g", "Guest", "", "", false,
                new CoopColonyLedger(), null));
    }
}
