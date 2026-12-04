package coop.pvp;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R5: "a PvP arena leaves no mark on the campaign", pinned as the predicates that implement it.
 *
 * <p>Every assertion here is a campaign-facing path the pump or the bridge consults. If any of them
 * ever flips, a training duel starts writing losses, results or campaign pause into a real save -
 * which is exactly the bug this class exists to make impossible to add by accident.
 */
class CoopPvpPolicyTest {

    @Test
    void aPvpBattleIsAlwaysATrainingBattle() {
        assertTrue(CoopPvpPolicy.isTraining(true));
        assertFalse(CoopPvpPolicy.isTraining(false));
    }

    @Test
    void aTrainingBattleHasNoCampaignBattleLifecycle() {
        assertFalse(CoopPvpPolicy.shouldRunCampaignBattleLifecycle(true));
        assertTrue(CoopPvpPolicy.shouldRunCampaignBattleLifecycle(false));
    }

    @Test
    void aTrainingBattleBuildsNoCampaignResultAndReportsNoLosses() {
        assertFalse(CoopPvpPolicy.shouldBuildCampaignResult(true));
        assertFalse(CoopPvpPolicy.shouldReportAllyLosses(true));
        assertTrue(CoopPvpPolicy.shouldBuildCampaignResult(false));
        assertTrue(CoopPvpPolicy.shouldReportAllyLosses(false));
    }

    @Test
    void aTrainingBattleDeploysNoPartnerMirrorAndPausesNobody() {
        assertFalse(CoopPvpPolicy.shouldDeployPartnerMirrors(true));
        assertFalse(CoopPvpPolicy.shouldPausePartnerForCombat(true));
        assertTrue(CoopPvpPolicy.shouldDeployPartnerMirrors(false));
        assertTrue(CoopPvpPolicy.shouldPausePartnerForCombat(false));
    }

    @Test
    void aTrainingBattleCannotReachASave() {
        assertFalse(CoopPvpPolicy.leavesSaveTraces(true));
        assertTrue(CoopPvpPolicy.leavesSaveTraces(false));
    }

    @Test
    void anArenaStartsOnlyWithALiveConnectedGuestThatSaidYes() {
        assertTrue(CoopPvpPolicy.mayStartArena(false, true, true));
        assertFalse(CoopPvpPolicy.mayStartArena(true, true, true), "host already fighting");
        assertFalse(CoopPvpPolicy.mayStartArena(false, false, true), "guest never accepted");
        assertFalse(CoopPvpPolicy.mayStartArena(false, true, false), "guest is gone");
    }

    @Test
    void theOfferButtonNeedsASessionAndNoBattle() {
        assertTrue(CoopPvpPolicy.mayOfferArena(true, true, false, false));
        assertFalse(CoopPvpPolicy.mayOfferArena(false, true, false, false));
        assertFalse(CoopPvpPolicy.mayOfferArena(true, false, false, false));
        assertFalse(CoopPvpPolicy.mayOfferArena(true, true, true, false));
        assertFalse(CoopPvpPolicy.mayOfferArena(true, true, false, true),
                "one outstanding offer at a time");
    }
}
