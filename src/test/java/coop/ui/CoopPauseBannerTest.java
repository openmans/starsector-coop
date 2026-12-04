package coop.ui;

import coop.net.CoopMessages;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The pause banner: who holds the shared pause and what exactly they are doing.
 *
 * <p>Born from live testing, where the HUD said only {@code paused by guest's screen} and neither
 * player could tell which of them had frozen the world or what they had opened. Every shape below is
 * asserted in both languages because the phrase is assembled per reason, not per string.
 */
class CoopPauseBannerTest {

    private static final String DOT = CoopHudState.SEPARATOR_DOT;

    @AfterEach
    void restoreLanguage() {
        CoopUiLang.setRussian(true);
    }

    @Test
    void aCombatPauseNamesTheEnemyFleetInRussian() {
        CoopUiLang.setRussian(true);
        assertEquals("Пауза · клиент Артур · бой с «Пиратский крейсер»",
                CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.COMBAT, "Пиратский крейсер", DOT));
    }

    @Test
    void aCombatPauseNamesTheEnemyFleetInEnglish() {
        CoopUiLang.setRussian(false);
        assertEquals("Paused · guest Artur · fighting \"Pirate Cruiser\"",
                CoopSessionStatus.formatPauseBanner("guest Artur",
                        CoopMessages.PauseReason.COMBAT, "Pirate Cruiser", DOT));
    }

    @Test
    void aTradePauseNamesTheStation() {
        CoopUiLang.setRussian(true);
        assertEquals("Пауза · клиент Артур · торговля со станцией «Jangala»",
                CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.TRADE, "Jangala", DOT));
        CoopUiLang.setRussian(false);
        assertEquals("Paused · guest Artur · trade at \"Jangala\"",
                CoopSessionStatus.formatPauseBanner("guest Artur",
                        CoopMessages.PauseReason.TRADE, "Jangala", DOT));
    }

    @Test
    void aDialogPauseNamesTheEntity() {
        CoopUiLang.setRussian(true);
        assertEquals("Пауза · клиент Артур · диалог с «Барра»",
                CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.DIALOG, "Барра", DOT));
    }

    @Test
    void aCoreTabIsAWordNotAnEngineId() {
        CoopUiLang.setRussian(true);
        assertEquals("Пауза · клиент Артур · экран флота",
                CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.SCREEN, "FLEET", DOT));
        assertEquals("Пауза · клиент Артур · трюм",
                CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.SCREEN, "CARGO", DOT));
        assertEquals("Пауза · клиент Артур · меню",
                CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.SCREEN, "MENU", DOT));

        CoopUiLang.setRussian(false);
        assertEquals("Paused · guest Artur · fleet screen",
                CoopSessionStatus.formatPauseBanner("guest Artur",
                        CoopMessages.PauseReason.SCREEN, "FLEET", DOT));
    }

    @Test
    void anUnknownTabStillReadsAsSomething() {
        CoopUiLang.setRussian(true);
        assertEquals("Пауза · клиент Артур · экран «SOMETHING_NEW»",
                CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.SCREEN, "SOMETHING_NEW", DOT));
    }

    @Test
    void aManualPauseAndAnUnexplainedOneStillSayWho() {
        CoopUiLang.setRussian(true);
        assertEquals("Пауза · клиент Артур · ручная пауза",
                CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.KEY, "", DOT));
        // The host pressing pause has no reason to give: the banner names the holder and stops.
        assertEquals("Пауза · хост",
                CoopSessionStatus.formatPauseBanner("хост",
                        CoopMessages.PauseReason.NONE, "", DOT));
        assertEquals("Пауза · хост",
                CoopSessionStatus.formatPauseBanner("хост", null, null, DOT));

        CoopUiLang.setRussian(false);
        assertEquals("Paused · host",
                CoopSessionStatus.formatPauseBanner("host", CoopMessages.PauseReason.NONE, "", DOT));
        assertEquals("Paused · host · manual pause",
                CoopSessionStatus.formatPauseBanner("host", CoopMessages.PauseReason.KEY, "", DOT));
    }

    @Test
    void anUnnamedTargetDegradesToTheGenericPhrase() {
        CoopUiLang.setRussian(true);
        assertEquals("Пауза · клиент Артур · бой",
                CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.COMBAT, "   ", DOT));
        assertEquals("Пауза · клиент Артур · экран",
                CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.SCREEN, "", DOT));
    }

    @Test
    void nobodyHoldingThePauseDrawsNothing() {
        assertEquals("", CoopSessionStatus.formatPauseBanner("", CoopMessages.PauseReason.NONE, "", DOT));
        assertEquals("", CoopSessionStatus.formatPauseBanner(null, null, null, DOT));
    }

    @Test
    void theBannerFallsBackToThePipeSeparatorWhenTheFontHasNoDot() {
        CoopUiLang.setRussian(true);
        String banner = CoopSessionStatus.formatPauseBanner("хост",
                CoopMessages.PauseReason.SCREEN, "FLEET", CoopHudState.SEPARATOR_PIPE);
        assertEquals("Пауза | хост | экран флота", banner);
        assertTrue(banner.indexOf('·') < 0, "no middle dot in the fallback form");
    }

    // ---- R8.5: the location segment -------------------------------------------------------------

    @Test
    void aSystemIsNamedBetweenTheHolderAndTheReason() {
        CoopUiLang.setRussian(true);
        assertEquals("Пауза · клиент Артур · Al Gebbar · экран флота",
                CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.SCREEN, "FLEET",
                        CoopPausePlace.system("Al Gebbar"), DOT));

        CoopUiLang.setRussian(false);
        assertEquals("Paused · guest Artur · Al Gebbar · fleet screen",
                CoopSessionStatus.formatPauseBanner("guest Artur",
                        CoopMessages.PauseReason.SCREEN, "FLEET",
                        CoopPausePlace.system("Al Gebbar"), DOT));
    }

    @Test
    void aStationAtATradePauseIsTheWholeAnswerAndIsNotRepeated() {
        CoopUiLang.setRussian(true);
        assertEquals("Пауза · клиент Артур · станция «Кумовская верфь»",
                CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.TRADE, "Кумовская верфь",
                        CoopPausePlace.station("Кумовская верфь"), DOT));

        CoopUiLang.setRussian(false);
        assertEquals("Paused · guest Artur · station \"Kumovskaya Verf\"",
                CoopSessionStatus.formatPauseBanner("guest Artur",
                        CoopMessages.PauseReason.TRADE, "Kumovskaya Verf",
                        CoopPausePlace.station("Kumovskaya Verf"), DOT));
    }

    @Test
    void hyperspaceIsItsOwnPlaceAndKeepsTheReason() {
        CoopUiLang.setRussian(true);
        assertEquals("Пауза · клиент Артур · гиперпространство · ручная пауза",
                CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.KEY, "",
                        CoopPausePlace.hyperspace(), DOT));
    }

    @Test
    void aLocationWithNoReasonStillAnswersWhereHeIs() {
        assertEquals("Пауза · клиент Артур · Al Gebbar",
                CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.NONE, "",
                        CoopPausePlace.system("Al Gebbar"), DOT));
    }

    @Test
    void anUnknownPlaceChangesNothingAboutTheOldShapes() {
        CoopUiLang.setRussian(true);
        assertEquals("Пауза · клиент Артур · экран флота",
                CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.SCREEN, "FLEET",
                        CoopPausePlace.unknown(), DOT));
        assertEquals(CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.SCREEN, "FLEET", DOT),
                CoopSessionStatus.formatPauseBanner("клиент Артур",
                        CoopMessages.PauseReason.SCREEN, "FLEET", CoopPausePlace.unknown(), DOT));
    }
}
