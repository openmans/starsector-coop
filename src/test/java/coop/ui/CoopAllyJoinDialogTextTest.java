package coop.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import coop.combat.CoopAllyReinforceCoordinator.JoinOffer;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The reinforcement prompt has to answer three questions before it asks for a decision: who is
 * fighting, which side the invited player would join, and how far away it is. The player's own name
 * and the side they join are highlighted, so the prompt never reads like somebody else's battle.
 */
class CoopAllyJoinDialogTextTest {

    private static final JoinOffer OFFER = new JoinOffer(
            "offer-1", "host-player", "Host", "Pirate Raiders", 950, 1_000L, "guest-1");

    @AfterEach
    void resetLanguage() {
        CoopUiLang.setRussian(false);
    }

    @Test
    void thePromptNamesTheFightTheSideAndThePlayer() {
        CoopUiLang.setRussian(true);
        List<String> lines = CoopAllyJoinDialogPlugin.invitationLines(OFFER, "Артур");

        assertEquals(4, lines.size());
        assertTrue(lines.get(1).contains("Host") && lines.get(1).contains("Pirate Raiders"),
                "the fight: " + lines.get(1));
        assertTrue(lines.get(2).contains("Артур") && lines.get(2).contains("Host"),
                "your own name and the side you join: " + lines.get(2));
        assertTrue(lines.get(2).contains("союзник"), "it says which side that is: " + lines.get(2));
        assertTrue(lines.get(3).contains("950"), "the distance: " + lines.get(3));
    }

    @Test
    void anUnnamedPlayerStillGetsASide() {
        CoopUiLang.setRussian(true);
        List<String> lines = CoopAllyJoinDialogPlugin.invitationLines(OFFER, "");
        assertTrue(lines.get(2).contains("ты"), "a nameless invite still says 'you': " + lines.get(2));
        assertTrue(lines.get(2).contains("Host"));
    }

    @Test
    void thePlayerNameAndTheSideAreTheHighlightedSubstrings() {
        String[] highlights = CoopAllyJoinDialogPlugin.sideHighlights(OFFER, "Артур");
        assertEquals(2, highlights.length);
        assertEquals("Артур", highlights[0]);
        assertEquals("Host", highlights[1]);
    }

    @Test
    void withoutANameOnlyTheSideIsHighlighted() {
        String[] highlights = CoopAllyJoinDialogPlugin.sideHighlights(OFFER, "  ");
        assertEquals(1, highlights.length);
        assertEquals("Host", highlights[0]);
    }

    @Test
    void theEnglishPromptSaysTheSameThing() {
        CoopUiLang.setRussian(false);
        List<String> lines = CoopAllyJoinDialogPlugin.invitationLines(OFFER, "Arthur");
        assertTrue(lines.get(2).contains("Arthur") && lines.get(2).contains("Host"));
        assertTrue(lines.get(2).contains("ally"), lines.get(2));
    }

    // ---- 0.4.5: how many ships ----------------------------------------------------------------

    @Test
    void theShipCountChoiceDefaultsToTheFlagshipOnly() {
        assertEquals(coop.combat.CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY,
                CoopAllyJoinDialogPlugin.DEFAULT_SCOPE,
                "the complaint was a guest who meant one ship and got the whole fleet");
    }

    @Test
    void theTwoShipCountOptionsAreVisibleAndTellThePlayerWhatEachSends() {
        CoopUiLang.setRussian(true);
        String flagship = CoopAllyJoinDialogPlugin.scopeOptionLabel(
                coop.combat.CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY,
                CoopAllyJoinDialogPlugin.DEFAULT_SCOPE);
        String wholeFleet = CoopAllyJoinDialogPlugin.scopeOptionLabel(
                coop.combat.CoopAllyDeployFilter.ShipScope.WHOLE_FLEET,
                CoopAllyJoinDialogPlugin.DEFAULT_SCOPE);

        assertTrue(flagship.startsWith("[X] "), "the default is visibly selected: " + flagship);
        assertTrue(flagship.contains("флагман"), flagship);
        assertTrue(wholeFleet.startsWith("[ ] "), "the other option is visibly not selected: " + wholeFleet);
        assertTrue(wholeFleet.contains("флот"), wholeFleet);
    }

    @Test
    void selectingTheWholeFleetMovesTheMarker() {
        CoopUiLang.setRussian(false);
        String flagship = CoopAllyJoinDialogPlugin.scopeOptionLabel(
                coop.combat.CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY,
                coop.combat.CoopAllyDeployFilter.ShipScope.WHOLE_FLEET);

        assertTrue(flagship.startsWith("[ ] "), flagship);
        assertTrue(CoopAllyJoinDialogPlugin.scopeOptionLabel(
                coop.combat.CoopAllyDeployFilter.ShipScope.WHOLE_FLEET,
                coop.combat.CoopAllyDeployFilter.ShipScope.WHOLE_FLEET).startsWith("[X] "));
    }
}
