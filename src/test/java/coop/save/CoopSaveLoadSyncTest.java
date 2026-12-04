package coop.save;

import coop.ui.CoopHudNotice;
import coop.ui.CoopUiLang;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Item "one player loads, everyone loads", unchanged at its two hard edges: which local save a
 * {@code SESSION_LOAD} campaign id resolves to, and what the guest is told when it has none.
 *
 * <p>Everything here is decided before the engine is touched - the index read is the only engine call
 * and it is replaced through {@link CoopSaveLoadSync#setRowSourceForTests} - so these tests run
 * without a game. The one engine call left, {@code cmdLoad()}, is skipped when there is no sector,
 * which is exactly what the "has a save" test exercises.
 *
 * <p>Language is global state ({@code CoopUiLang}), so each test pins it: an assertion written
 * against English otherwise passes alone and fails in the full suite after some other test switched
 * the UI to Russian.
 */
class CoopSaveLoadSyncTest {

    private static final long NOW = 1_000_000L;

    private static CoopSaveIndexSchema.Row row(String campaignId, String dir, String character,
                                               long savedAt) {
        return new CoopSaveIndexSchema.Row(campaignId, dir, character, 7, 1_000L,
                "Cycle 206, Kerenth 12", savedAt, null, "HOST", "MN-42", "small", "young");
    }

    @BeforeEach
    void pinLanguageAndClearTheHud() {
        CoopUiLang.setRussian(false);
        CoopHudNotice.clear();
    }

    @AfterEach
    void restoreTheRealRowSource() {
        CoopSaveLoadSync.setRowSourceForTests(null);
        CoopHudNotice.clear();
        CoopUiLang.setRussian(false);
    }

    // ---- the lookup ------------------------------------------------------------------------------

    @Test
    void theSaveIsResolvedByCampaignIdNotByFolderName() {
        CoopSaveLoadSync.setRowSourceForTests(() -> List.of(
                row("camp-a", "save_Kaz_1", "Kaz Alba", 100L),
                row("camp-b", "save_Rin_1", "Rin Vale", 200L)));

        assertEquals("save_Kaz_1", CoopSaveLoadSync.findLocalSave("camp-a").saveDirName());
        assertEquals("save_Rin_1", CoopSaveLoadSync.findLocalSave("camp-b").saveDirName());
        assertNull(CoopSaveLoadSync.findLocalSave("camp-c"), "a campaign this install never saved");
    }

    @Test
    void theNewestSaveOfTheCampaignIsTheOneToLoad() {
        CoopSaveLoadSync.setRowSourceForTests(() -> List.of(
                row("camp-a", "save_old", "Kaz Alba", 100L),
                row("camp-a", "save_new", "Kaz Alba", 300L),
                row("camp-a", "save_mid", "Kaz Alba", 200L)));

        assertEquals("save_new", CoopSaveLoadSync.findLocalSave("camp-a").saveDirName());
    }

    @Test
    void aBlankCampaignIdResolvesToNothingRatherThanToTheNewestRow() {
        CoopSaveLoadSync.setRowSourceForTests(() -> List.of(row("camp-a", "save_Kaz_1", "Kaz", 100L)));

        assertNull(CoopSaveLoadSync.findLocalSave(null));
        assertNull(CoopSaveLoadSync.findLocalSave(""));
        assertNull(CoopSaveLoadSync.findLocalSave("   "));
    }

    @Test
    void aRowWithoutAFolderNameIsNotALoadableSave() {
        CoopSaveLoadSync.setRowSourceForTests(() ->
                List.of(row("camp-a", "", "Kaz Alba", 100L), row("camp-b", "", "Rin Vale", 200L)));

        assertNull(CoopSaveLoadSync.findLocalSave("camp-a"),
                "the folder is what the player picks; a row that cannot name one is not a save");
        assertFalse(CoopSaveLoadSync.hasLocalSave("camp-a"));
    }

    @Test
    void anUnreadableIndexIsNoSaveRatherThanACrash() {
        CoopSaveLoadSync.setRowSourceForTests(() -> {
            throw new IllegalStateException("common file is not valid JSON");
        });

        assertNull(CoopSaveLoadSync.findLocalSave("camp-a"));
    }

    // ---- the two behaviours ----------------------------------------------------------------------

    @Test
    void aCampaignThisInstallHasNeverSavedGetsTheAskForTheSaveLine() {
        CoopSaveLoadSync.setRowSourceForTests(List::of);

        boolean opened = CoopSaveLoadSync.openLoadFor("camp-missing", "Kaz Alba");

        assertFalse(opened, "there is nothing to open");
        String shown = CoopHudNotice.current(System.currentTimeMillis());
        assertTrue(shown.contains("no save of"), shown);
        assertTrue(shown.contains("Ask them to send"), shown);
        assertTrue(shown.contains("seed"), shown);
    }

    @Test
    void aCampaignThisInstallHasASaveOfOpensTheLoadScreenAndSaysWhichSave() {
        CoopSaveLoadSync.setRowSourceForTests(() ->
                List.of(row("camp-abc-123", "save_Kaz_1", "Kaz Alba", 100L)));

        boolean opened = CoopSaveLoadSync.openLoadFor("camp-abc-123", "Kaz Alba");

        // With no sector there is no picker to call; what matters here is that the save was found,
        // the notice named it, and the caller was told to expect the load screen.
        assertTrue(opened);
        String shown = CoopHudNotice.current(System.currentTimeMillis());
        assertTrue(shown.contains("camp-abc"), "the campaign is named by its short id: " + shown);
        assertTrue(shown.contains("Kaz Alba"), "the save to pick is named: " + shown);
        assertTrue(shown.contains("Load your save"), shown);
    }

    // ---- the text ---------------------------------------------------------------------------------

    @Test
    void theLoadNoticeNamesTheCampaignAndTheCharacterInBothLanguages() {
        CoopSaveIndexSchema.Row save = row("camp-abc-123", "save_Kaz_1", "Kaz Alba", 100L);

        String english = CoopSaveLoadSync.loadNoticeText("camp-abc-123", save);
        assertTrue(english.startsWith("Co-op: your partner loaded campaign camp-abc."), english);
        assertTrue(english.contains("\"Kaz Alba\""), english);

        CoopUiLang.setRussian(true);

        String russian = CoopSaveLoadSync.loadNoticeText("camp-abc-123", save);
        assertTrue(russian.contains("напарник загрузил кампанию camp-abc"), russian);
        assertTrue(russian.contains("«Kaz Alba»"), russian);
    }

    @Test
    void aSaveWithoutACharacterNameStillProducesAReadableNotice() {
        CoopSaveIndexSchema.Row save = row("camp-abc-123", "save_Kaz_1", "", 100L);

        String english = CoopSaveLoadSync.loadNoticeText("camp-abc-123", save);

        assertEquals("Co-op: your partner loaded campaign camp-abc."
                + " Load your save from the list to follow them.", english);
        assertEquals("save_Kaz_1", CoopSaveLoadSync.saveLabel(save),
                "a save with no character is named by its folder");
    }

    @Test
    void theReminderNamesTheCampaignAndTheSaveToLoad() {
        String english = CoopSaveLoadSync.reminderText("camp-abc-123", "Kaz Alba");

        assertTrue(english.contains("campaign camp-abc;"), english);
        assertTrue(english.contains("load your save \"Kaz Alba\""), english);
        assertTrue(english.contains("to continue together"), english);

        CoopUiLang.setRussian(true);

        String russian = CoopSaveLoadSync.reminderText("camp-abc-123", "Kaz Alba");
        assertTrue(russian.contains("напарник загрузил кампанию camp-abc"), russian);
        assertTrue(russian.contains("«Kaz Alba»"), russian);
    }

    // ---- the timing -------------------------------------------------------------------------------

    @Test
    void theReminderWaitsThenRepeatsNoFasterThanItsFloorAndStops() {
        CoopSessionLoadReminder reminder = new CoopSessionLoadReminder();
        reminder.arm("camp-abc-123", "Kaz Alba", NOW);

        assertTrue(reminder.armed());
        assertEquals("camp-abc-123", reminder.campaignId());
        assertEquals("Kaz Alba", reminder.saveLabel());
        assertNull(reminder.dueText(NOW), "nothing on the frame the load notice was posted");
        assertNull(reminder.dueText(NOW + CoopSessionLoadReminder.DELAY_MILLIS - 1L),
                "nothing before the delay is up");

        long firstAt = NOW + CoopSessionLoadReminder.DELAY_MILLIS;
        String first = reminder.dueText(firstAt);
        assertNotNull(first, "the guest is still in its campaign: nudge it");
        assertTrue(first.contains("Kaz Alba"), first);

        assertNull(reminder.dueText(firstAt + 1L),
                "a frame-by-frame caller must not get the line twice");
        assertNull(reminder.dueText(firstAt + CoopSessionLoadReminder.REPEAT_MILLIS - 1L),
                "and never sooner than the 30 s floor");

        assertNotNull(reminder.dueText(firstAt + CoopSessionLoadReminder.REPEAT_MILLIS),
                "a second nudge is allowed after the floor");
        assertNotNull(reminder.dueText(firstAt + 2L * CoopSessionLoadReminder.REPEAT_MILLIS),
                "and a third");
        assertNull(reminder.dueText(firstAt + 10L * CoopSessionLoadReminder.REPEAT_MILLIS),
                "then it stops rather than nagging for the rest of a solo session");
        assertFalse(reminder.armed());
        assertTrue(reminder.timedOut(),
                "running out of nudges is a timeout: the guest never loaded");
        assertEquals(CoopSessionLoadReminder.MAX_NUDGES, 3);
    }

    @Test
    void anUnarmedReminderSaysNothingAndCanBeCleared() {
        CoopSessionLoadReminder reminder = new CoopSessionLoadReminder();

        assertFalse(reminder.armed());
        assertNull(reminder.dueText(NOW + CoopSessionLoadReminder.DELAY_MILLIS * 10L));

        reminder.arm("camp-abc-123", "Kaz Alba", NOW);
        reminder.clear();

        assertFalse(reminder.armed(), "a cleared reminder cannot fire later");
        assertFalse(reminder.timedOut(), "a cleared reminder did not time out, it was forgotten");
        assertEquals("", reminder.campaignId());
        assertNull(reminder.dueText(NOW + CoopSessionLoadReminder.DELAY_MILLIS * 10L));
    }

    @Test
    void aReminderWithoutACampaignCannotBeArmed() {
        CoopSessionLoadReminder reminder = new CoopSessionLoadReminder();

        reminder.arm("", "Kaz Alba", NOW);
        assertFalse(reminder.armed());
        assertNull(reminder.dueText(NOW + CoopSessionLoadReminder.DELAY_MILLIS));

        reminder.arm(null, null, NOW);
        assertFalse(reminder.armed());
    }

    @Test
    void aReminderForASaveWithNoNameStillReadsAsASentence() {
        String english = CoopSaveLoadSync.reminderText("camp-abc-123", "");

        assertEquals("Co-op: your partner loaded campaign camp-abc; load your save"
                + " to continue together.", english);
    }
}
