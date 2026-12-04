package coop.sandbox;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11: the no-consequences rules and the entry gates. */
class CoopSandboxPolicyTest {

    @Test
    void aSandboxIsTrainingAndTrainsNothingIntoTheCampaign() {
        assertTrue(CoopSandboxPolicy.isTraining(true));
        assertFalse(CoopSandboxPolicy.shouldBuildCampaignResult(true));
        assertFalse(CoopSandboxPolicy.shouldReportAllyLosses(true));
        assertFalse(CoopSandboxPolicy.shouldDeployPartnerMirrors(true));
        assertFalse(CoopSandboxPolicy.shouldPausePartnerForCombat(true));
        assertFalse(CoopSandboxPolicy.leavesSaveTraces(true));
        assertFalse(CoopSandboxPolicy.shouldRunCampaignBattleLifecycle(true));
    }

    @Test
    void anOrdinaryBattleKeepsEveryCampaignBehaviour() {
        assertTrue(CoopSandboxPolicy.shouldBuildCampaignResult(false));
        assertTrue(CoopSandboxPolicy.shouldReportAllyLosses(false));
        assertTrue(CoopSandboxPolicy.shouldDeployPartnerMirrors(false));
        assertTrue(CoopSandboxPolicy.shouldPausePartnerForCombat(false));
        assertTrue(CoopSandboxPolicy.leavesSaveTraces(false));
        assertTrue(CoopSandboxPolicy.shouldRunCampaignBattleLifecycle(false));
    }

    @Test
    void aSandboxNeverDeclaresAVerdict() {
        assertFalse(CoopSandboxPolicy.shouldDeclareResultOnLastShip());
    }

    @Test
    void onlyThePlayerSideCanBeFlown() {
        assertTrue(CoopSandboxPolicy.canSeatOnTeam(0));
        assertFalse(CoopSandboxPolicy.canSeatOnTeam(1));
        assertFalse(CoopSandboxPolicy.canSeatOnTeam(7));
    }

    @Test
    void theOfferNeedsOneGuestAndNoBattle() {
        assertTrue(CoopSandboxPolicy.mayOfferSandbox(true, true, false, false, 1));
        assertFalse(CoopSandboxPolicy.mayOfferSandbox(true, true, true, false, 1));
        assertFalse(CoopSandboxPolicy.mayOfferSandbox(true, true, false, true, 1));
        assertFalse(CoopSandboxPolicy.mayOfferSandbox(true, true, false, false, 2));
        assertFalse(CoopSandboxPolicy.mayOfferSandbox(false, true, false, false, 1));
    }

    @Test
    void theArenaStartsOnlyOnAnAcceptFromAConnectedGuest() {
        assertTrue(CoopSandboxPolicy.mayStartArena(false, true, true));
        assertFalse(CoopSandboxPolicy.mayStartArena(true, true, true));
        assertFalse(CoopSandboxPolicy.mayStartArena(false, false, true));
        assertFalse(CoopSandboxPolicy.mayStartArena(false, true, false));
    }

    @Test
    void aSeatedHullIsProtectedFromRemovalAndToggles() {
        assertFalse(CoopSandboxPolicy.canRemove(true));
        assertTrue(CoopSandboxPolicy.canRemove(false));
        assertFalse(CoopSandboxPolicy.canConfigureHull(true));
        assertTrue(CoopSandboxPolicy.canConfigureHull(false));
    }
}
