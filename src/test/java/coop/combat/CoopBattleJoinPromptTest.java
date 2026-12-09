package coop.combat;

import coop.combat.CoopAllyReinforceCoordinator.JoinOutcome;
import coop.combat.CoopBattleJoinPrompt.Banner;
import coop.combat.CoopBattleJoinPrompt.State;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R13: every transition of the join prompt, without an engine. The model owns two clocks (offer
 * expiry, arena watchdog) and one gate (range), so this is where "can it get stuck?" is answered:
 * there must be no reachable state in which the banner is drawn and pressing it does nothing.
 */
class CoopBattleJoinPromptTest {

    private static final long T0 = 1_000_000L;
    private static final String BATTLE = "battle-corvus-7";

    private final CoopBattleJoinPrompt prompt = new CoopBattleJoinPrompt();

    @Test
    void anIdlePromptDrawsNothing() {
        assertEquals(State.IDLE, prompt.state());
        assertNull(prompt.activeBanner());
        assertFalse(prompt.actionAvailable());
        assertEquals("battle.join", prompt.actionId());
        assertEquals(CoopBattleJoinPrompt.ACTION_ID, prompt.actionId());
    }

    @Test
    void anOfferRaisesAnEnabledBannerNamingPartnerAndPlace() {
        assertTrue(prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0));

        assertEquals(State.OFFERED, prompt.state());
        Banner banner = prompt.activeBanner();
        assertNotNull(banner);
        assertEquals("Бой · Артур · Corvus", banner.text());
        assertEquals("[Вступить]", banner.actionLabel());
        assertEquals("battle.join", banner.actionId());
        assertTrue(banner.actionEnabled());
        assertTrue(prompt.actionAvailable());
        assertEquals(T0 + 30_000L, prompt.expiresAtMillis());
    }

    @Test
    void theSameBattleIsNotOfferedTwice() {
        prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);

        assertFalse(prompt.offer(BATTLE, "offer-2", "Артур", "Corvus", T0 + 500L),
                "one banner per battle: the scan runs every frame");
        assertEquals("offer-1", prompt.offerId());
        assertEquals(T0 + 30_000L, prompt.expiresAtMillis(), "the first deadline stands");
    }

    @Test
    void aSettledBattleReopensOnAFreshOffer() {
        prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);
        prompt.decline();

        assertTrue(prompt.offer(BATTLE, "offer-2", "Артур", "Corvus", T0 + 1_000L));
        assertEquals(State.OFFERED, prompt.state());
        assertEquals("offer-2", prompt.offerId());
    }

    @Test
    void aDifferentBattleReplacesTheBanner() {
        prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);
        prompt.decline();

        assertTrue(prompt.offer("battle-jangala-2", "offer-9", "Борис", "Jangala", T0 + 10L));

        assertEquals("battle-jangala-2", prompt.battleId());
        assertEquals("Бой · Борис · Jangala", prompt.activeBanner().text());
        assertTrue(prompt.actionAvailable());
        assertFalse(prompt.aboutBattle(BATTLE));
        assertTrue(prompt.aboutBattle("battle-jangala-2"));
    }

    @Test
    void anEmptyBattleIdIsNotAnOffer() {
        assertFalse(prompt.offer("", T0));
        assertFalse(prompt.offer(null, T0));
        assertEquals(State.IDLE, prompt.state());
    }

    @Test
    void anUnansweredOfferLapsesIntoDeclinedNotIntoNothing() {
        prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);

        assertFalse(prompt.tick(T0 + 29_999L));
        assertEquals(State.OFFERED, prompt.state());

        assertTrue(prompt.tick(T0 + 30_000L));
        assertEquals(State.DECLINED, prompt.state());
        assertNotNull(prompt.activeBanner(), "the fight is still on: the banner stays");
        assertTrue(prompt.actionAvailable(), "and it can still be pressed");
    }

    @Test
    void decliningKeepsTheBannerAndTheAction() {
        prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);

        assertTrue(prompt.decline());
        assertEquals(State.DECLINED, prompt.state());
        assertEquals("[Вступить]", prompt.activeBanner().actionLabel());
        assertTrue(prompt.actionAvailable(), "R13: a decline is not a permanent no");
        assertFalse(prompt.decline(), "declining twice is not a transition");
    }

    @Test
    void pressingJoinEntersJoiningAndDisablesTheAction() {
        prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);

        assertTrue(prompt.beginJoin(T0 + 1_000L));
        assertEquals(State.JOINING, prompt.state());
        assertEquals(T0 + 1_000L, prompt.joinStartedAtMillis());
        assertFalse(prompt.actionAvailable(), "pressing twice must not send twice");
        assertTrue(prompt.activeBanner().text().contains("вступаю"));
    }

    @Test
    void beginJoinWithoutAnExplicitClockUsesTheLastTick() {
        prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);
        prompt.tick(T0 + 2_500L);

        assertTrue(prompt.beginJoin());
        assertEquals(T0 + 2_500L, prompt.joinStartedAtMillis());
    }

    @Test
    void theArenaWatchdogReturnsToTheCampaignWithAReason() {
        prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);
        prompt.beginJoin(T0 + 1_000L);

        assertFalse(prompt.tick(T0 + 1_000L + 7_999L), "eight seconds is the whole allowance");
        assertEquals(State.JOINING, prompt.state());

        assertTrue(prompt.tick(T0 + 1_000L + 8_000L));
        assertEquals(State.UNAVAILABLE, prompt.state());
        assertEquals(CoopBattleJoinPrompt.REASON_ARENA_TIMEOUT, prompt.reason());
        Banner banner = prompt.activeBanner();
        assertEquals("[Повторить]", banner.actionLabel());
        assertEquals(CoopBattleJoinPrompt.REASON_ARENA_TIMEOUT, banner.reason());
        assertTrue(banner.actionEnabled(), "a watchdog is not a dead end: pressing again retries");
    }

    @Test
    void theWatchdogIsNotAClockForAnIdleOrDeclinedPrompt() {
        prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);
        prompt.decline();

        assertFalse(prompt.tick(T0 + 60_000L));
        assertEquals(State.DECLINED, prompt.state(), "a declined banner lives until the battle ends");
    }

    @Test
    void aJoinedVerdictSettlesTheBanner() {
        prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);
        prompt.beginJoin(T0 + 1_000L);

        assertTrue(prompt.onVerdict(JoinOutcome.JOINED, T0 + 2_000L));

        assertEquals(State.JOINED, prompt.state());
        assertTrue(prompt.activeBanner().text().contains("вы в бою"));
        assertFalse(prompt.actionAvailable());
        assertFalse(prompt.tick(T0 + 600_000L), "no watchdog on a joined battle");
    }

    @Test
    void everyRefusalPutsTheButtonBackIntoAUsableState() {
        for (JoinOutcome refusal : new JoinOutcome[]{
                JoinOutcome.NO_BATTLE, JoinOutcome.NO_MIRROR, JoinOutcome.JOIN_FAILED,
                JoinOutcome.LIVE_3D_UNAVAILABLE, JoinOutcome.DECLINED}) {
            CoopBattleJoinPrompt fresh = new CoopBattleJoinPrompt();
            fresh.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);
            fresh.beginJoin(T0 + 1_000L);

            assertTrue(fresh.onVerdict(refusal, T0 + 2_000L), refusal + " must be a transition");
            assertEquals(State.DECLINED, fresh.state(), refusal + " leaves the choice with the player");
            assertTrue(fresh.actionAvailable(), refusal + " must not leave a dead button");
            assertEquals(refusal, fresh.lastVerdict(), "the feed line names the verdict");
        }
    }

    @Test
    void aVerdictForAnIdlePromptIsIgnored() {
        assertFalse(prompt.onVerdict(JoinOutcome.JOINED, T0));
        assertEquals(State.IDLE, prompt.state());
    }

    @Test
    void leavingTheRadiusDisablesTheActionAndComingBackRestoresIt() {
        prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);

        assertTrue(prompt.availableInRange(false));
        assertEquals(State.UNAVAILABLE, prompt.state());
        assertEquals(CoopBattleJoinPrompt.REASON_OUT_OF_RANGE, prompt.reason());
        Banner far = prompt.activeBanner();
        assertFalse(far.actionEnabled());
        assertEquals(CoopBattleJoinPrompt.REASON_OUT_OF_RANGE, far.reason(), "«подлети ближе» is the reason");
        assertFalse(prompt.actionAvailable());

        assertTrue(prompt.availableInRange(true));
        assertEquals(State.OFFERED, prompt.state(), "the offer it hid behind comes back");
        assertTrue(prompt.actionAvailable());
        assertEquals("", prompt.activeBanner().reason());
    }

    @Test
    void comingBackAfterTheOfferLapsedRestoresADeclinedBanner() {
        prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);
        prompt.availableInRange(false);
        prompt.tick(T0 + 40_000L);

        assertTrue(prompt.availableInRange(true));
        assertEquals(State.DECLINED, prompt.state(), "the offer expired while out of range");
        assertTrue(prompt.actionAvailable());
    }

    @Test
    void theRangeGateDoesNotInterruptAJoinInFlight() {
        prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);
        prompt.beginJoin(T0 + 1_000L);

        assertFalse(prompt.availableInRange(false));
        assertEquals(State.JOINING, prompt.state());
    }

    @Test
    void aDeclinedBannerAlsoGoesUnavailableOutOfRangeAndBack() {
        prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);
        prompt.decline();
        prompt.availableInRange(false);

        assertEquals(State.UNAVAILABLE, prompt.state());
        assertEquals(CoopBattleJoinPrompt.REASON_OUT_OF_RANGE, prompt.activeBanner().reason());

        prompt.availableInRange(true);
        assertEquals(State.DECLINED, prompt.state());
        assertTrue(prompt.actionAvailable());
    }

    @Test
    void theEndOfTheBattleClearsEverything() {
        prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);
        prompt.decline();

        assertTrue(prompt.onBattleEnded());

        assertEquals(State.IDLE, prompt.state());
        assertEquals("", prompt.battleId());
        assertNull(prompt.activeBanner());
        assertFalse(prompt.onBattleEnded(), "ending twice is not a transition");
    }

    @Test
    void theBannerDropsAMissingNameInsteadOfAnEmptySegment() {
        prompt.offer(BATTLE, T0);

        assertEquals("Бой", prompt.activeBanner().text());
        prompt.offer("battle-2", "", "Артур", "", T0 + 1L);
        assertEquals("Бой · Артур", prompt.activeBanner().text());
    }

    @Test
    void aResetLeavesNoBannerBehind() {
        prompt.offer(BATTLE, "offer-1", "Артур", "Corvus", T0);
        prompt.beginJoin(T0 + 1_000L);

        prompt.reset();

        assertEquals(State.IDLE, prompt.state());
        assertNull(prompt.activeBanner());
        assertTrue(prompt.inRange());
    }

    @Test
    void theOfferTimeoutIsTheCoordinatorTimeout() {
        assertEquals(CoopAllyReinforceCoordinator.OFFER_TIMEOUT_MILLIS,
                CoopBattleJoinPrompt.OFFER_TIMEOUT_MILLIS);
        assertEquals(8_000L, CoopBattleJoinPrompt.ARENA_WATCHDOG_MILLIS);
    }
}
