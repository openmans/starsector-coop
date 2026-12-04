package coop.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * The launcher opens in Russian, and a stored {@code en} from the older settings schema is dropped
 * exactly once. Both decisions are pure functions so they can be stated without touching the real
 * preference store of the machine running the tests.
 */
class CoopLauncherI18nTest {

    @Test
    void theDefaultLanguageIsRussian() {
        assertEquals(CoopLauncherI18n.Lang.RU, CoopLauncherI18n.resolve(""));
        assertEquals(CoopLauncherI18n.Lang.RU, CoopLauncherI18n.resolve(null));
        assertEquals(CoopLauncherI18n.Lang.RU, CoopLauncherI18n.resolve("ru"));
        assertEquals(CoopLauncherI18n.Lang.RU, CoopLauncherI18n.resolve("RU"));
    }

    /** The one-shot: before the marker exists, a saved "en" is treated as the old default. */
    @Test
    void aSavedEnglishIsResetOnceBeforeTheMarkerExists() {
        assertTrue(CoopLauncherI18n.shouldResetSavedEnglish("", "en"));
        assertTrue(CoopLauncherI18n.shouldResetSavedEnglish(null, "EN"));
    }

    /** After the marker, a saved English is the player's own choice and is honoured. */
    @Test
    void aSavedEnglishAfterTheMarkerIsThePlayersChoice() {
        assertFalse(CoopLauncherI18n.shouldResetSavedEnglish(
                CoopLauncherI18n.RU_DEFAULT_MARKER, "en"));
        assertEquals(CoopLauncherI18n.Lang.EN, CoopLauncherI18n.resolve("en"));
    }

    @Test
    void aRussianOrEmptyChoiceIsNeverDisturbed() {
        assertFalse(CoopLauncherI18n.shouldResetSavedEnglish("", "ru"));
        assertFalse(CoopLauncherI18n.shouldResetSavedEnglish("", ""));
        assertFalse(CoopLauncherI18n.shouldResetSavedEnglish(
                CoopLauncherI18n.RU_DEFAULT_MARKER, ""));
    }

    /** Nothing the main window shows may be missing from the dictionary. */
    @Test
    void everyMainWindowStringHasARussianTranslation() {
        List<String> mainWindow = List.of(
                "STARSECTOR COOP",
                "Game folder",
                "Translation",
                "Log",
                "Browse .exe",
                "Open folder",
                "Bug report",
                "Log folder",
                "Clear",
                "Launch",
                "Update",
                "Reinstall",
                "Install ready",
                "Details",
                "Up to date",
                "Update available",
                "Check updates",
                "Auto-scroll",
                "Also update the game's Russian translation",
                "Host and guest are inside the game: the green CO-OP button and F7.");
        for (String en : mainWindow) {
            if ("STARSECTOR COOP".equals(en)) {
                continue; // the wordmark is the product name; it is not translated anywhere
            }
            assertTrue(CoopLauncherI18n.hasRu(en), "No Russian translation for: " + en);
            assertNotEquals(en, CoopLauncherI18n.t(CoopLauncherI18n.Lang.RU, en),
                    "Russian translation is the English text: " + en);
        }
    }

    /** R7.0: the player asked for the switch by its Russian name, so the label must be translated. */
    @Test
    void theThreeDModeSwitchIsRussianInTheRussianLauncher() {
        assertEquals("3D mode (3D Sector)",
                CoopLauncherI18n.t(CoopLauncherI18n.Lang.EN, "3D mode (3D Sector)"));
        assertEquals("Режим 3D (3D Sector)",
                CoopLauncherI18n.t(CoopLauncherI18n.Lang.RU, "3D mode (3D Sector)"));
    }
}
