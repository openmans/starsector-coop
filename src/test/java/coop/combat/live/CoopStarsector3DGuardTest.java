package coop.combat.live;

import coop.combat.live.CoopStarsector3DGuard.Decision;
import coop.config.CoopOptionsRegistry;
import coop.config.CoopOptionsRegistry.Option;
import coop.config.CoopOptionsRegistry.Tier;
import coop.config.CoopOptionsRegistry.Type;
import coop.ui.CoopOptionsView;
import coop.ui.CoopUiLang;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R7.0: the fuse between the co-op live arena and the 3D Sector mod.
 *
 * <p>Everything the handlers branch on is asserted here, with no game running: the four-case
 * decision table, which of its answers actually stops live piloting, the exact sentence the player
 * was promised, and the option's registration and default. The engine reads
 * ({@code ModManagerAPI.isModEnabled}, the option stack) are deliberately not exercised: they are
 * two thin wrapped calls whose only contract is "a failure means no 3D", which is the default row
 * of the table.
 */
class CoopStarsector3DGuardTest {

    @AfterEach
    void resetLanguage() {
        CoopUiLang.resetForTests();
        CoopStarsector3DGuard.clearForcedDecisionForTests();
    }

    // ---- the decision table ---------------------------------------------------------------------

    @Test
    void theModAbsentMeansNothingChangesWhateverTheOptionSays() {
        assertEquals(Decision.NO_3D, CoopStarsector3DGuard.decide(false, false));
        assertEquals(Decision.NO_3D, CoopStarsector3DGuard.decide(false, true));
    }

    @Test
    void aThreeDBattleWithTheOptionOffBlocksLivePiloting() {
        assertEquals(Decision.LIVE_PILOTING_BLOCKED, CoopStarsector3DGuard.decide(true, false));
    }

    @Test
    void aThreeDBattleWithTheOptionOnKeepsTheOldBehaviourAndOnlyWarns() {
        assertEquals(Decision.LIVE_PILOTING_UNSUPPORTED, CoopStarsector3DGuard.decide(true, true));
    }

    @Test
    void onlyTheBlockedAnswerStopsLivePiloting() {
        assertFalse(Decision.NO_3D.blocksLivePiloting());
        assertTrue(Decision.LIVE_PILOTING_BLOCKED.blocksLivePiloting());
        assertFalse(Decision.LIVE_PILOTING_UNSUPPORTED.blocksLivePiloting());

        assertFalse(Decision.NO_3D.threeDBattle());
        assertTrue(Decision.LIVE_PILOTING_BLOCKED.threeDBattle());
        assertTrue(Decision.LIVE_PILOTING_UNSUPPORTED.threeDBattle());
    }

    /**
     * The seam a handler test needs: {@link CoopStarsector3DGuard#decision()} answers the forced
     * state without a game, and with the seam cleared a headless JVM (no {@code SettingsAPI}, no mod
     * manager) resolves to {@link Decision#NO_3D} instead of throwing.
     */
    @Test
    void theLiveAnswerFallsBackToNoThreeDWithoutAGame() {
        CoopStarsector3DGuard.forceDecisionForTests(Decision.LIVE_PILOTING_BLOCKED);
        assertEquals(Decision.LIVE_PILOTING_BLOCKED, CoopStarsector3DGuard.decision());

        CoopStarsector3DGuard.clearForcedDecisionForTests();
        assertEquals(Decision.NO_3D, CoopStarsector3DGuard.decision());
    }

    // ---- the sentence the player was promised ----------------------------------------------------

    @Test
    void theRussianFeedLineIsTheOneTheBriefNamed() {
        CoopUiLang.setRussian(true);

        assertEquals("3D-бой: живое пилотирование недоступно (включите «Режим 3D» в Coop Options)",
                CoopStarsector3DGuard.blockedFeedLine());
    }

    @Test
    void theEnglishFeedLineSaysTheSameThing() {
        CoopUiLang.setRussian(false);

        String line = CoopStarsector3DGuard.blockedFeedLine();
        assertTrue(line.startsWith("3D battle: live piloting is unavailable"), line);
        assertTrue(line.contains("3D mode"), line);
        assertTrue(line.contains("Coop Options"), line);
    }

    /** The detail travels in a delimited wire field; a curly quote or a newline there would be a bug. */
    @Test
    void theWireDetailStaysAsciiAndSingleLine() {
        String detail = CoopStarsector3DGuard.blockedDetail();

        assertFalse(detail.isEmpty());
        assertFalse(detail.contains("\n"), detail);
        for (int i = 0; i < detail.length(); i++) {
            char c = detail.charAt(i);
            assertTrue(c >= 32 && c < 127, "non-ASCII char in the wire detail: " + c);
        }
    }

    // ---- the option -----------------------------------------------------------------------------

    @Test
    void theOptionIsRegisteredOnTheClientTierOffByDefault() {
        assertEquals("coop.integration.starsector3d", CoopStarsector3DGuard.OPTION_KEY);

        Option option = CoopOptionsRegistry.require(CoopStarsector3DGuard.OPTION_KEY);
        assertEquals(Type.BOOL, option.type());
        assertEquals(Tier.CLIENT, option.tier());
        assertEquals("false", option.defaultValue());
        assertFalse(option.dOnly(), "the player must be able to set it, so it cannot be -D-only");
        assertFalse(option.description().isBlank());
        assertTrue(option.coerce("true").clean());
        assertEquals("false", option.coerce(null).value());
    }

    @Test
    void theLabelExistsInBothLanguages() {
        CoopUiLang.setRussian(false);
        String en = CoopOptionsView.label(CoopStarsector3DGuard.OPTION_KEY);
        assertTrue(en.contains("3D"), en);
        assertNotEquals(CoopStarsector3DGuard.OPTION_KEY, en);

        CoopUiLang.setRussian(true);
        assertEquals("Режим 3D (3D Sector)",
                CoopOptionsView.label(CoopStarsector3DGuard.OPTION_KEY));
    }

    @Test
    void theOptionsPageHasATooltipForItAndOnlyForIt() {
        assertTrue(CoopOptionsView.tooltip(CoopStarsector3DGuard.OPTION_KEY).length() > 80);

        CoopUiLang.setRussian(true);
        assertTrue(CoopOptionsView.tooltip(CoopStarsector3DGuard.OPTION_KEY).contains("3D"));
        assertEquals("", CoopOptionsView.tooltip(CoopOptionsRegistry.HUD_CORNER));
    }
}
