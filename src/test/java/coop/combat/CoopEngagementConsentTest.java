package coop.combat;

import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import coop.fleet.CoopMirrorTags;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The rule behind the R13 live defect fix: an engagement is resolved only by an action the player
 * took — engage, watch, or sim — and never by co-op's bookkeeping, a standing toggle, or a timeout.
 * The pending and declined states are the interesting ones: they mean "fleets engaged, no result".
 */
class CoopEngagementConsentTest {

    @Test
    void onlyAnExplicitChoiceLetsTheEngineResolveTheFight() {
        assertTrue(CoopEngagementConsent.resolvesOnItsOwn(CoopEngagementConsent.Choice.ENGAGE));
        assertTrue(CoopEngagementConsent.resolvesOnItsOwn(CoopEngagementConsent.Choice.WATCH));
        assertTrue(CoopEngagementConsent.resolvesOnItsOwn(CoopEngagementConsent.Choice.SIM));
    }

    @Test
    void anUnansweredPromptStaysPendingHoweverLongItWaits() {
        assertFalse(CoopEngagementConsent.resolvesOnItsOwn(CoopEngagementConsent.Choice.PENDING));
        assertTrue(CoopEngagementConsent.holdsFleetsEngaged(CoopEngagementConsent.Choice.PENDING));
        assertEquals(CoopEngagementConsent.Choice.PENDING,
                CoopEngagementConsent.afterWaiting(CoopEngagementConsent.Choice.PENDING, Long.MAX_VALUE / 4),
                "silence is never converted into a resolution");
    }

    @Test
    void decliningKeepsTheFleetsEngagedInsteadOfSimulatingThem() {
        assertTrue(CoopEngagementConsent.holdsFleetsEngaged(CoopEngagementConsent.Choice.DECLINED));
        assertEquals(CoopEngagementConsent.Choice.DECLINED,
                CoopEngagementConsent.afterWaiting(CoopEngagementConsent.Choice.DECLINED, 600_000L));
    }

    @Test
    void aStandingAvailabilityIsNotConsentForThisBattle() {
        assertFalse(CoopEngagementConsent.standingAvailabilityIsConsent());
        assertEquals(CoopEngagementConsent.Choice.PENDING, CoopEngagementConsent.observed(false));
        assertFalse(CoopEngagementConsent.consentedToThisBattle(false));
        assertEquals(CoopEngagementConsent.Choice.ENGAGE, CoopEngagementConsent.observed(true));
        assertTrue(CoopEngagementConsent.consentedToThisBattle(true));
    }

    @Test
    void theThreatWatcherHoldsAMirrorThatWasNeverGivenADecision() {
        // Toggle off: always held, exactly the pre-0.1.4 behaviour.
        assertTrue(CoopNpcThreatWatcher.mustHoldBattle(false, false));
        assertTrue(CoopNpcThreatWatcher.mustHoldBattle(false, true));
        // Toggle on, no per-battle decision: the 0.6.5 live defect — held, not resolved.
        assertTrue(CoopNpcThreatWatcher.mustHoldBattle(true, false));
        // Toggle on and the owner decided this engagement: vanilla fights it, as before.
        assertFalse(CoopNpcThreatWatcher.mustHoldBattle(true, true));
    }

    @Test
    void aMirrorWithoutAConsentStampReportsNoDecisionAndOneWithItReportsEngage() {
        assertEquals(CoopEngagementConsent.Choice.PENDING,
                CoopNpcThreatWatcher.battleConsent(mirror(false)));
        assertEquals(CoopEngagementConsent.Choice.ENGAGE,
                CoopNpcThreatWatcher.battleConsent(mirror(true)));
        assertNull(CoopNpcThreatWatcher.battleConsent(null));
        assertNull(CoopNpcThreatWatcher.battleConsent(unreadable()), "unreadable is never a yes");
    }

    // ---- fakes -----------------------------------------------------------------------------------

    private static CampaignFleetAPI mirror(boolean consent) {
        MemoryAPI memory = (MemoryAPI) Proxy.newProxyInstance(
                MemoryAPI.class.getClassLoader(), new Class<?>[] {MemoryAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getBoolean", "contains" -> args != null
                            && CoopMirrorTags.ENGAGEMENT_CONSENT_FLAG.equals(args[0]) && consent;
                    case "toString" -> "Memory";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        return fleetWithMemory(memory);
    }

    private static CampaignFleetAPI unreadable() {
        return fleetWithMemory(null);
    }

    private static CampaignFleetAPI fleetWithMemory(MemoryAPI memory) {
        return (CampaignFleetAPI) Proxy.newProxyInstance(
                CampaignFleetAPI.class.getClassLoader(), new Class<?>[] {CampaignFleetAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMemoryWithoutUpdate" -> memory;
                    case "getName" -> "partner Ayo";
                    case "toString" -> "Mirror";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }
}
