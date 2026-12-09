package coop.ui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The wording of the in-game reference, on both languages. {@link CoopSessionHelp} is pure text by
 * construction — {@link CoopSessionIntel} does the drawing — so the content that a player actually
 * reads can be asserted here without a tooltip or a running game.
 */
class CoopSessionHelpTest {

    /**
     * Long enough for the longest item (a two-code sentence) and short enough that anything growing
     * into a paragraph fails the build: this panel is a checklist, not a manual.
     */
    private static final int MAX_ITEM_CHARS = 160;

    @BeforeEach
    void englishByDefault() {
        CoopUiLang.setRussian(false);
    }

    @AfterEach
    void resetLanguage() {
        CoopUiLang.resetForTests();
    }

    @Test
    void theListIsBetweenEightAndTenSingleLineItems() {
        List<String> items = CoopSessionHelp.items();

        assertTrue(items.size() >= CoopSessionHelp.MIN_ITEMS,
                "too short to answer the support questions: " + items.size());
        assertTrue(items.size() <= CoopSessionHelp.MAX_ITEMS,
                "a scrolling page is not a quick reference: " + items.size());
        assertEquals(CoopSessionHelp.MIN_ITEMS, 8);
        assertEquals(CoopSessionHelp.MAX_ITEMS, 15);
        assertEquals(15, items.size(), "R13 added the standing battle banner line");
    }

    @Test
    void everyItemIsOneShortLine() {
        for (String item : CoopSessionHelp.items()) {
            assertFalse(item.isBlank(), "an empty bullet is a rendering artefact");
            assertFalse(item.contains("\n"), "a wrapped bullet reads as two items: " + item);
            assertTrue(item.length() <= MAX_ITEM_CHARS, item.length() + " chars: " + item);
        }
    }

    @Test
    void englishItemsNameTheHotkeysTheScreensAndTheLogCodes() {
        String all = String.join("\n", CoopSessionHelp.items());

        assertTrue(all.contains("F7"), "the host / join dialog key is the first question: " + all);
        assertTrue(all.contains("CO-OP"), "the title-screen lobby button is named next to F7: " + all);
        assertTrue(all.contains("Coop Session (Intel"), "the page this help lives on explains itself: " + all);
        assertTrue(all.contains("F8"), "chat key: " + all);
        assertTrue(all.contains("F9"), "the partner-fleet cards key (R6.4): " + all);
        assertTrue(all.contains("F11"), "the log marker key: " + all);
        assertTrue(all.contains("F10"), "the R8.1 mark-for-partner key: " + all);
        assertTrue(all.contains("COOP-MARK"), "what F11 actually writes: " + all);
        assertTrue(all.contains("observer"), "the AI-ally observer join: " + all);
        assertTrue(all.contains("Kick"), "where the kick control is: " + all);
        assertTrue(all.contains("starsector.log"), "the file a bug report needs: " + all);
        assertTrue(all.contains("Bug report"), "the launcher's one-click pack: " + all);
        assertTrue(all.contains("COOP-CRYPTO"), all);
        assertTrue(all.contains("coop.password") && all.contains("coop.encryption"),
                "the crypto code is only actionable with the two settings named: " + all);
        assertTrue(all.contains("COOP-MODS"), all);
        assertTrue(all.contains("COOP-SEED") && all.contains("COOP-GAME") && all.contains("COOP-SESSION"),
                "the rest of the family is one line, not three: " + all);
        assertTrue(all.contains("COOP row"), "the new HUD row is explained where players look: " + all);
        assertTrue(all.contains("Battle banner") && all.contains("until the fight ends"),
                "R13: the standing join line and how long it lasts: " + all);
    }

    @Test
    void russianItemsCoverTheSameGround() {
        CoopUiLang.setRussian(true);
        String all = String.join("\n", CoopSessionHelp.items());

        assertTrue(all.contains("F7") && all.contains("F8") && all.contains("F11"),
                "keys are not translated: " + all);
        assertTrue(all.contains("CO-OP") && all.contains("Coop Session"),
                "the title lobby and this page are named in the Russian list: " + all);
        assertTrue(all.contains("F9") && all.contains("флот напарника"),
                "the R6.4 key is in the Russian list too: " + all);
        assertTrue(all.contains("F10") && all.contains("метка напарнику"),
                "the R8.1 key and what it does: " + all);
        assertTrue(all.contains("где напарник"), "the R8.2 HUD row: " + all);
        assertTrue(all.contains("COOP-MARK"), all);
        assertTrue(all.contains("наблюдателем"), "the observer join: " + all);
        assertTrue(all.contains("Выгнать"), "the kick control: " + all);
        assertTrue(all.contains("starsector.log"), all);
        assertTrue(all.contains("Bug report"), "the launcher button keeps its English name: " + all);
        assertTrue(all.contains("COOP-CRYPTO") && all.contains("COOP-MODS"), all);
        assertTrue(all.contains("coop.password") && all.contains("coop.encryption"), all);
        assertTrue(all.contains("Баннер боя") && all.contains("до конца боя"),
                "R13's line is in the Russian list too: " + all);
    }

    @Test
    void theTwoLanguagesAreActuallyDifferent() {
        List<String> english = List.copyOf(CoopSessionHelp.items());
        CoopUiLang.setRussian(true);

        assertNotEquals(english, CoopSessionHelp.items());
    }

    @Test
    void theHeadingIntroAndButtonFollowTheLanguage() {
        assertEquals("Help", CoopSessionHelp.heading());
        assertEquals("Help", CoopSessionHelp.buttonLabel(false));
        assertEquals("Hide help", CoopSessionHelp.buttonLabel(true));
        assertTrue(CoopSessionHelp.intro().contains("checklist"));

        CoopUiLang.setRussian(true);

        assertEquals("Помощь", CoopSessionHelp.heading());
        assertEquals("Помощь", CoopSessionHelp.buttonLabel(false));
        assertEquals("Скрыть справку", CoopSessionHelp.buttonLabel(true));
        assertTrue(CoopSessionHelp.intro().contains("памятка"));
    }
}
