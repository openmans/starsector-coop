package coop.combat.live;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The right mouse button's shield, both halves of the 0.4.2 report.
 *
 * <p>On the client: one click has to flip the pilot's intent once — not twice, and not be undone by
 * a state frame that left the authority before the click did. On the authority: an engine that
 * refuses to raise the shield has to be distinguishable from a packet that never arrived.
 */
class CoopShieldIntentTest {

    // ---- client: the click is the intent -----------------------------------------------------

    @Test
    void aClickRaisesTheShieldEvenThoughNoAuthorityHasAnsweredYet() {
        CoopShieldIntent intent = new CoopShieldIntent();
        intent.reset(false);

        assertTrue(intent.click(1_000L), "the puppet must show the click's answer at once");
        assertTrue(intent.desired());
        assertTrue(intent.isPending(1_000L));
    }

    @Test
    void aSecondClickLowersItAgain() {
        CoopShieldIntent intent = new CoopShieldIntent();
        intent.reset(false);

        intent.click(1_000L);
        assertFalse(intent.click(1_100L), "the button is a toggle: the second press asks for down");
        assertTrue(intent.isPending(1_100L), "and the new click owns its own window");
    }

    @Test
    void theStreamCannotUndoTheClickInsideItsWindow() {
        CoopShieldIntent intent = new CoopShieldIntent();
        intent.reset(false);
        intent.click(1_000L);

        // The authority has not heard about the click yet, so every state frame in the window still
        // says "down". None of them may take the shield back down.
        assertEquals(CoopShieldIntent.Settle.PENDING, intent.settle(false, 1_050L));
        assertTrue(intent.desired(), "a stale state frame must not undo the click");
        assertEquals(CoopShieldIntent.Settle.PENDING, intent.settle(false, 1_000L + CoopShieldIntent.PENDING_MILLIS - 1L));
        assertTrue(intent.desired());
    }

    @Test
    void anAgreeingStateFrameConfirmsTheClickAndClosesTheWindow() {
        CoopShieldIntent intent = new CoopShieldIntent();
        intent.reset(false);
        intent.click(1_000L);

        assertEquals(CoopShieldIntent.Settle.CONFIRMED, intent.settle(true, 1_080L));
        assertTrue(intent.desired());
        assertFalse(intent.isPending(1_080L), "an answered click stops owning the shield");

        // From here the authority is the truth again, in both directions.
        assertEquals(CoopShieldIntent.Settle.TRACKED, intent.settle(false, 2_000L));
        assertFalse(intent.desired());
    }

    @Test
    void aWindowThatRunsOutAdoptsTheAuthorityInsteadOfDemandingTheShieldForever() {
        CoopShieldIntent intent = new CoopShieldIntent();
        intent.reset(false);
        intent.click(1_000L);

        assertEquals(CoopShieldIntent.Settle.GAVE_UP,
                intent.settle(false, 1_000L + CoopShieldIntent.PENDING_MILLIS));
        assertFalse(intent.desired(), "an overloaded or shieldless hull must not leave the client asking");
        assertFalse(intent.isPending(1_000L + CoopShieldIntent.PENDING_MILLIS));
    }

    @Test
    void anIdleIntentSimplyFollowsTheStream() {
        CoopShieldIntent intent = new CoopShieldIntent();
        intent.reset(false);

        assertEquals(CoopShieldIntent.Settle.TRACKED, intent.settle(true, 5_000L));
        assertTrue(intent.desired(), "a shield the authority raised on its own is ours to show");
        assertEquals(CoopShieldIntent.Settle.TRACKED, intent.settle(false, 5_100L));
        assertFalse(intent.desired());
    }

    @Test
    void aPhaseHoldAndANewHullBothResetTheWindow() {
        CoopShieldIntent intent = new CoopShieldIntent();
        intent.reset(false);
        intent.click(1_000L);

        intent.setDesired(true);
        assertFalse(intent.isPending(1_000L), "a level hold has no click to wait for");

        intent.click(1_000L);
        intent.reset(true);
        assertTrue(intent.desired(), "a hull arrives showing its own shield");
        assertFalse(intent.isPending(1_000L));
    }

    @Test
    void theWindowIsLongEnoughForARoundTripButNotForAStuckShield() {
        assertTrue(CoopShieldIntent.PENDING_MILLIS >= 500L,
                "a state frame every 50-100 ms plus a round trip has to fit inside the window");
        assertTrue(CoopShieldIntent.PENDING_MILLIS <= 2_500L,
                "but a shield the engine refuses must be given up quickly enough to not read as stuck");
    }

    // ---- client: whose press is it ----------------------------------------------------------

    @Test
    void onlyAShieldedLiveHullOutsideTheCommandUiClaimsTheRightButton() {
        assertTrue(CoopCombatInputCapture.claimsShieldKey(true, true, false, false));
        assertFalse(CoopCombatInputCapture.claimsShieldKey(false, true, false, false),
                "a hull with no shield keeps vanilla's key to itself (phase hulls are level-held)");
        assertFalse(CoopCombatInputCapture.claimsShieldKey(true, false, false, false));
        assertFalse(CoopCombatInputCapture.claimsShieldKey(true, true, true, false));
        assertFalse(CoopCombatInputCapture.claimsShieldKey(true, true, false, true),
                "in the command UI the right button is a cursor, not a shield");
    }

    @Test
    void anIdleCaptureSimplyFollowsTheStream() {
        CoopCombatInputCapture capture = new CoopCombatInputCapture();
        capture.reset();

        assertFalse(capture.onAuthoritativeShield(false, 1_000L, 7), "nothing pending: the stream rules");
        assertFalse(capture.desiredShieldOn());
        assertTrue(capture.onAuthoritativeShield(true, 1_100L, 7),
                "and it raises the shield when the authority does");
        assertFalse(capture.isShieldIntentPending(1_100L));
    }

    // ---- authority: the engine's refusal ----------------------------------------------------

    @Test
    void aHealthyShieldHasNoRefusal() {
        assertNull(CoopRemotePilotShipAI.shieldRefusalReason(true, false, false, true));
        assertNull(CoopRemotePilotShipAI.shieldRefusalReason(false, true, false, false),
                "lowering a shield is never refused, and is never worth a refusal line");
    }

    @Test
    void theThreeEngineRefusalsAreNamed() {
        String noShield = CoopRemotePilotShipAI.shieldRefusalReason(false, false, false, true);
        assertTrue(noShield != null && noShield.contains("no shield"), String.valueOf(noShield));

        String flux = CoopRemotePilotShipAI.shieldRefusalReason(true, true, false, true);
        assertTrue(flux != null && flux.contains("overloaded"), String.valueOf(flux));

        String wreck = CoopRemotePilotShipAI.shieldRefusalReason(true, false, true, true);
        assertTrue(wreck != null && wreck.contains("wreck"), String.valueOf(wreck));
    }

    @Test
    void anUnansweredRequestIsRetriedSlowlyNotEveryFrame() {
        assertTrue(CoopRemotePilotShipAI.SHIELD_RETRY_MILLIS >= 100L,
                "every issue is a real toggle: retrying per frame is a 60 Hz flicker");
        assertTrue(CoopRemotePilotShipAI.SHIELD_RETRY_MILLIS <= 1_000L,
                "a held click still has to reach a shield that just came out of overload");
    }
}
