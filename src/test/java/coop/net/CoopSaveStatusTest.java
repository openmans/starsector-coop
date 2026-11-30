package coop.net;

import coop.ui.CoopUiLang;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8.3: the pairing rules behind the "оба сохранились" line.
 *
 * <p>The whole feature is one question — "has the other side written a save since my own?" — and the
 * answer has to survive three awkward cases that a UI-only implementation gets wrong: the saves can
 * arrive in either order, a reliable replay can deliver the same report twice, and the next save by
 * either side must start a new round instead of leaving the old "both saved" on screen. Those three
 * are the state machine's, and they are asserted here without an engine, a socket or a clock.
 */
class CoopSaveStatusTest {

    private CoopSaveStatus status;

    @BeforeEach
    void freshState() {
        CoopUiLang.setRussian(false);
        status = new CoopSaveStatus();
    }

    @AfterEach
    void resetLanguage() {
        CoopUiLang.resetForTests();
    }

    @Test
    void nothingIsSaidBeforeAnySave() {
        CoopSaveStatus.View view = status.view();

        assertFalse(view.localSaved());
        assertFalse(view.remoteSaved());
        assertFalse(view.bothSaved());
        assertEquals("", CoopSaveStatus.hudLine(view, 1_000L, " | "));
        assertFalse(status.take().any(), "a fresh session owes the feed nothing");
    }

    @Test
    void aLocalSaveOpensTheRoundAndSaysOnlyYourHalf() {
        long now = 10_000L;

        long seq = status.noteLocalSave(now);
        assertEquals(1L, seq, "the first save of a session is sequence 1");
        CoopSaveStatus.Announcement announcement = status.take();

        assertTrue(announcement.localLine());
        assertFalse(announcement.partnerLine());
        assertFalse(announcement.bothLine());
        CoopSaveStatus.View view = status.view();
        assertTrue(view.waitingForPartner());
        assertFalse(view.bothVisible(now));
        assertEquals("Save: you saved | waiting for partner",
                CoopSaveStatus.hudLine(view, now, " | "));
    }

    @Test
    void thePartnerSaveCompletesTheRoundAndReplacesTheSideLine() {
        long now = 10_000L;
        status.noteLocalSave(now);
        status.take();

        assertTrue(status.noteRemoteSave(1L, now + 3_000L));
        CoopSaveStatus.Announcement announcement = status.take();

        assertFalse(announcement.localLine(), "the pair line already says this side saved");
        assertFalse(announcement.partnerLine(), "and that the partner did");
        assertTrue(announcement.bothLine());
        assertTrue(status.view().bothSaved());
        assertFalse(status.take().any(), "one pair, one announcement");
    }

    @Test
    void thePartnerCanSaveFirst() {
        long now = 10_000L;

        assertTrue(status.noteRemoteSave(1L, now));
        CoopSaveStatus.Announcement partnerOnly = status.take();
        assertTrue(partnerOnly.partnerLine());
        assertFalse(partnerOnly.bothLine());
        assertEquals("Save: partner saved | waiting for yours",
                CoopSaveStatus.hudLine(status.view(), now, " | "));

        status.noteLocalSave(now + 1_000L);
        CoopSaveStatus.Announcement completed = status.take();
        assertTrue(completed.bothLine());
        assertFalse(completed.localLine());
    }

    @Test
    void aSaveThatCompletesTheRoundLateAlsoGetsItsOwnLine() {
        long now = 10_000L;
        assertTrue(status.noteRemoteSave(1L, now));
        status.take();

        status.noteLocalSave(now + CoopSaveStatus.SIDE_LINE_GAP_MILLIS + 1_000L);
        CoopSaveStatus.Announcement announcement = status.take();

        assertTrue(announcement.localLine(),
                "a save that waited minutes behind a screen is news on both sides");
        assertTrue(announcement.bothLine());
    }

    @Test
    void anOrdinarySavePairReadsAsTwoLinesNotThree() {
        long now = 10_000L;
        status.noteLocalSave(now);
        status.take();

        status.noteRemoteSave(1L, now + 4_000L);
        CoopSaveStatus.Announcement announcement = status.take();

        assertFalse(announcement.partnerLine(),
                "the pair line already says the partner saved: " + announcement);
        assertTrue(announcement.bothLine());
    }

    @Test
    void aReplayedOrOutOfOrderReportCannotCompleteTheRound() {
        long now = 10_000L;
        assertTrue(status.noteRemoteSave(5L, now));
        status.take();

        assertFalse(status.noteRemoteSave(5L, now + 100L), "the same sequence is a replay");
        assertFalse(status.noteRemoteSave(4L, now + 200L), "an older one is stale");
        assertFalse(status.noteRemoteSave(0L, now + 300L), "a zero sequence cannot be a save");

        CoopSaveStatus.View view = status.view();
        assertTrue(view.waitingForLocal());
        assertFalse(view.bothSaved());
        assertFalse(status.take().any());
    }

    @Test
    void theNextSaveByEitherSideOpensANewRound() {
        long now = 10_000L;
        status.noteLocalSave(now);
        status.noteRemoteSave(1L, now + 1_000L);
        status.take();
        assertTrue(status.view().bothSaved());

        status.noteLocalSave(now + 60_000L);
        CoopSaveStatus.View view = status.view();
        assertFalse(view.bothSaved(), "a new save clears the old pair");
        assertTrue(view.waitingForPartner());
        assertTrue(status.take().localLine());
    }

    @Test
    void aFreshPartnerSaveAfterACompletedRoundAlsoOpensANewRound() {
        long now = 10_000L;
        status.noteLocalSave(now);
        status.noteRemoteSave(1L, now + 1_000L);
        status.take();

        assertTrue(status.noteRemoteSave(2L, now + 90_000L));
        CoopSaveStatus.Announcement announcement = status.take();
        assertTrue(announcement.partnerLine());
        assertFalse(announcement.bothLine());
        assertTrue(status.view().waitingForLocal());
    }

    @Test
    void theBothRowFadesAfterFiveMinutes() {
        long now = 10_000L;
        status.noteLocalSave(now);
        status.noteRemoteSave(1L, now);

        CoopSaveStatus.View view = status.view();
        assertTrue(view.bothVisible(now));
        assertTrue(view.bothVisible(now + CoopSaveStatus.HUD_VISIBLE_MILLIS - 1L));
        assertFalse(view.bothVisible(now + CoopSaveStatus.HUD_VISIBLE_MILLIS),
                "the row is a confirmation, not a state");
        assertEquals("", CoopSaveStatus.hudLine(view,
                now + CoopSaveStatus.HUD_VISIBLE_MILLIS + 1L, " | "));
    }

    @Test
    void theBothLineIsTheSentenceTheFeatureExistsFor() {
        assertEquals("Both saved - safe to quit", CoopSaveStatus.feedBothLine());

        CoopUiLang.setRussian(true);
        assertEquals("Оба сохранились — можно выходить", CoopSaveStatus.feedBothLine());
        long now = 1_000L;
        CoopSaveStatus fresh = new CoopSaveStatus();
        fresh.noteLocalSave(now);
        fresh.noteRemoteSave(1L, now);
        assertEquals("Оба сохранились — можно выходить",
                CoopSaveStatus.hudLine(fresh.view(), now, " | "));
    }

    @Test
    void theFeedNamesThePartnerAndSpeaksBothLanguages() {
        assertEquals("Co-op: you saved. Waiting for your partner.", CoopSaveStatus.feedLocalLine());
        assertEquals("Co-op: Артур saved. Waiting for yours.",
                CoopSaveStatus.feedPartnerLine(" Артур "));

        CoopUiLang.setRussian(true);
        assertEquals("Кооп: вы сохранились. Ждём напарника.", CoopSaveStatus.feedLocalLine());
        assertEquals("Кооп: напарник сохранился (Артур). Ждём ваш сейв.",
                CoopSaveStatus.feedPartnerLine("Артур"));
        assertEquals("Кооп: напарник сохранился (Напарник). Ждём ваш сейв.",
                CoopSaveStatus.feedPartnerLine("  "));
    }

    @Test
    void resetForgetsTheRoundAndTheDuplicateHistory() {
        long now = 5_000L;
        status.noteLocalSave(now);
        status.noteRemoteSave(9L, now);
        status.take();

        status.reset();

        assertFalse(status.view().bothSaved());
        assertEquals(0L, status.view().localTotal());
        assertTrue(status.noteRemoteSave(1L, now),
                "a new session numbers from 1 again and must not read as a replay");
        assertEquals(1L, status.noteLocalSave(now),
                "the local sequence restarts with the session");
    }
}
