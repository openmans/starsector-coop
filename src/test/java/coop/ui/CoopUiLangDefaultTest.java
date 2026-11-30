package coop.ui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The in-game surfaces open in Russian unless English was chosen explicitly, and a stale
 * {@code EN} left behind by an older build is migrated once (same rule and marker key as the
 * desktop launcher) instead of quietly keeping the whole mod in English.
 */
class CoopUiLangDefaultTest {

    @AfterEach
    void resetLanguage() {
        CoopUiLang.resetForTests();
    }

    @Test
    void withNoExplicitChoiceThePlayerWindowOpensInRussian() {
        CoopUiLang.resetForTests();
        assertTrue(CoopUiLang.isRussianPlayerUi(), "CO-OP card and Host/Join dialog default to RU");
        assertFalse(CoopUiLang.isRussian(), "the internal surfaces keep their deterministic EN default");
        assertTrue(CoopUiLang.trPlayerUi("Player: ", "Игрок: ").startsWith("Игрок"));
    }

    @Test
    void anExplicitEnglishChoiceWins() {
        CoopUiLang.setRussian(false);
        assertFalse(CoopUiLang.isRussianPlayerUi());
        assertFalse(CoopUiLang.isRussian());
        assertTrue(CoopUiLang.trPlayerUi("Player: ", "Игрок: ").startsWith("Player"));
    }

    @Test
    void anExplicitRussianChoiceWins() {
        CoopUiLang.setRussian(true);
        assertTrue(CoopUiLang.isRussianPlayerUi());
        assertTrue(CoopUiLang.isRussian());
    }

    @Test
    void togglingFromTheDefaultGoesToEnglishBecauseTheDefaultAlreadyIsRussian() {
        CoopUiLang.resetForTests();
        boolean next = CoopUiLang.toggle();
        assertFalse(next);
        assertFalse(CoopUiLang.isRussianPlayerUi());
        assertTrue(CoopUiLang.toggle());
    }

    @Test
    void aStoredEnglishFromBeforeTheRussianDefaultIsDroppedExactlyOnce() {
        assertTrue(CoopUiLang.shouldDropStaleEnglish("", "EN"));
        assertTrue(CoopUiLang.shouldDropStaleEnglish(null, "en"));
        assertFalse(CoopUiLang.shouldDropStaleEnglish(CoopUiLang.RU_DEFAULT_MARKER, "EN"),
                "after the marker, an explicit EN is a choice and must be honoured");
        assertFalse(CoopUiLang.shouldDropStaleEnglish("", "RU"));
        assertFalse(CoopUiLang.shouldDropStaleEnglish("", ""));
        assertFalse(CoopUiLang.shouldDropStaleEnglish("", null));
    }

    @Test
    void onlyAnExplicitEnglishResolvesToEnglish() {
        assertTrue(CoopUiLang.resolveSavedRussian(""));
        assertTrue(CoopUiLang.resolveSavedRussian(null));
        assertTrue(CoopUiLang.resolveSavedRussian("RU"));
        assertTrue(CoopUiLang.resolveSavedRussian("ru"));
        assertFalse(CoopUiLang.resolveSavedRussian("EN"));
        assertFalse(CoopUiLang.resolveSavedRussian("en"));
    }

    @Test
    void theHeaderOffersRuThenEnSegments() {
        assertArrayEquals(new String[] { "RU", "EN" }, CoopUiLang.languageSegments());
    }
}
