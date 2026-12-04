package coop.time;

import coop.net.CoopMessages;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoopSharedPauseCoordinatorTest {

    @Test
    void effectivePausedIsOrOfHostGuestKeyGuestScreenAndCombatIntents() {
        for (int mask = 0; mask < 16; mask++) {
            boolean host = (mask & 1) != 0;
            boolean key = (mask & 2) != 0;
            boolean screen = (mask & 4) != 0;
            boolean combat = (mask & 8) != 0;

            CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
            coordinator.setHostPauseIntent(host);
            // Distinct, increasing seqs so both guest intents are applied (last-writer-wins debounce).
            coordinator.applyGuestKeyPauseIntent(key, 1L);
            coordinator.applyGuestScreenPauseIntent(screen, 2L);
            coordinator.setEitherInCombat(combat);

            boolean expected = host || key || screen || combat;
            assertEquals(expected, coordinator.effectivePaused(),
                    "host=" + host + " key=" + key + " screen=" + screen + " combat=" + combat);
        }
    }

    @Test
    void guestPauseKeyPressIsForwardedAsOppositeOfObservedState() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();

        // Running -> a press wants to pause.
        coordinator.setObservedPaused(false);
        coordinator.recordGuestPauseKeyPress();
        assertTrue(coordinator.consumeGuestKeyPress());
        assertTrue(coordinator.desiredKeyPause());
        // Press is consumed once.
        assertFalse(coordinator.consumeGuestKeyPress());

        // Paused -> a press wants to run.
        coordinator.setObservedPaused(true);
        coordinator.recordGuestPauseKeyPress();
        assertTrue(coordinator.consumeGuestKeyPress());
        assertFalse(coordinator.desiredKeyPause());
    }

    @Test
    void guestScreenLevelChangeDetection() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();

        assertTrue(coordinator.updateGuestScreenLevel(true));   // opened -> changed
        assertFalse(coordinator.updateGuestScreenLevel(true));  // still open -> no change
        assertTrue(coordinator.updateGuestScreenLevel(false));  // closed -> changed
        assertFalse(coordinator.updateGuestScreenLevel(false)); // still closed -> no change
    }

    @Test
    void hostMayOverrideGuestKeyPauseButNotGuestScreenPause() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.applyGuestKeyPauseIntent(true, 1L);
        coordinator.applyGuestScreenPauseIntent(true, 2L);
        coordinator.setObservedPaused(true);

        // Host taps pause while paused: clears its own intent + the guest's manual (key) pause...
        coordinator.onHostPauseKey();

        assertFalse(coordinator.hostPauseIntent());
        assertFalse(coordinator.guestKeyPauseIntent());
        // ...but the guest's screen pause survives, so the world stays paused.
        assertTrue(coordinator.guestScreenPauseIntent());
        assertTrue(coordinator.effectivePaused());
    }

    @Test
    void hostPauseKeyAssertsPauseWhenRunning() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setObservedPaused(false);

        coordinator.onHostPauseKey();

        assertTrue(coordinator.hostPauseIntent());
        assertTrue(coordinator.effectivePaused());
    }

    @Test
    void guestPauseIntentAppliesLastWriterWinsBySeq() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();

        assertTrue(coordinator.applyGuestKeyPauseIntent(true, 5L));
        assertTrue(coordinator.guestKeyPauseIntent());

        // Stale (lower) seq is ignored.
        assertFalse(coordinator.applyGuestKeyPauseIntent(false, 3L));
        assertTrue(coordinator.guestKeyPauseIntent());

        // Equal seq is ignored.
        assertFalse(coordinator.applyGuestKeyPauseIntent(false, 5L));
        assertTrue(coordinator.guestKeyPauseIntent());

        // Newer seq wins (and the seq counter is shared with screen intents).
        assertTrue(coordinator.applyGuestScreenPauseIntent(true, 6L));
        assertFalse(coordinator.applyGuestKeyPauseIntent(false, 6L));
        assertTrue(coordinator.applyGuestKeyPauseIntent(false, 7L));
        assertFalse(coordinator.guestKeyPauseIntent());
    }

    @Test
    void forceClearGuestKeyPauseLeavesScreenPause() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.applyGuestKeyPauseIntent(true, 1L);
        coordinator.applyGuestScreenPauseIntent(true, 2L);

        coordinator.forceClearGuestKeyPauseIntent();

        assertFalse(coordinator.guestKeyPauseIntent());
        assertTrue(coordinator.guestScreenPauseIntent());
    }

    @Test
    void nextLocalSeqIsMonotonic() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        assertEquals(1L, coordinator.nextLocalSeq());
        assertEquals(2L, coordinator.nextLocalSeq());
        assertEquals(3L, coordinator.nextLocalSeq());
    }

    @Test
    void resetClearsAllIntentState() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setHostPauseIntent(true);
        coordinator.applyGuestKeyPauseIntent(true, 9L);
        coordinator.applyGuestScreenPauseIntent(true, 10L);
        coordinator.setEitherInCombat(true);
        coordinator.updateGuestScreenLevel(true);
        coordinator.recordGuestPauseKeyPress();
        coordinator.setObservedPaused(true);
        coordinator.nextLocalSeq();

        coordinator.reset();

        assertFalse(coordinator.hostPauseIntent());
        assertFalse(coordinator.guestKeyPauseIntent());
        assertFalse(coordinator.guestScreenPauseIntent());
        assertFalse(coordinator.eitherInCombat());
        assertFalse(coordinator.guestScreenLevel());
        assertFalse(coordinator.consumeGuestKeyPress());
        assertFalse(coordinator.observedPaused());
        assertFalse(coordinator.effectivePaused());
        // The applied-seq tracker is reset, so the next intent (any seq) is accepted again.
        assertTrue(coordinator.applyGuestKeyPauseIntent(true, 1L));
        assertEquals(1L, coordinator.nextLocalSeq());
    }

    @Test
    void guestKeyPressDoesNotQueueAPhantomPauseWhileHostHoldsTheWorldPaused() {
        // Regression: host holds the world paused; the guest taps pause meaning "let me run". The
        // forwarded value is the opposite of the observed (paused) state -> false, so no phantom pause
        // is asserted on the host.
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setObservedPaused(true); // guest clock mirrors the host's paused clock

        coordinator.recordGuestPauseKeyPress();

        assertTrue(coordinator.consumeGuestKeyPress());
        assertFalse(coordinator.desiredKeyPause());
    }

    @Test
    void pauseIntentMessageRoundTrips() {
        CoopMessages.Message message = CoopMessages.pauseIntent(
                "session-z", 4L, 7000L, CoopMessages.PauseSource.KEY, true, 11L);
        CoopMessages.Message decoded = CoopMessages.decode(CoopMessages.encode(message));

        assertEquals(CoopMessages.Type.PAUSE_INTENT, decoded.type());
        assertEquals("session-z", decoded.sessionId());
        assertEquals(4L, decoded.seq());
        assertEquals(7000L, decoded.sentAtMillis());
        assertEquals("KEY", CoopMessages.requiredPayloadString(decoded, "source"));
        assertEquals("true", CoopMessages.requiredPayloadString(decoded, "paused"));
        assertEquals(11L, CoopMessages.requiredPayloadLong(decoded, "intentSeq"));
    }

    // ---- Phase 20.2 reconnect hold ----------------------------------------------------------------

    @Test
    void theReconnectHoldPausesTheWorldAndNoPauseKeyClearsIt() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setReconnectHold(true);

        assertTrue(coordinator.reconnectHold());
        assertTrue(coordinator.effectivePaused());

        // The host tapping pause resolves against the observed (paused) clock and clears its own
        // intent -- but the hold is not a player's choice and survives.
        coordinator.setObservedPaused(true);
        coordinator.onHostPauseKey();

        assertFalse(coordinator.hostPauseIntent());
        assertTrue(coordinator.effectivePaused(), "only the grace window closing releases the hold");

        coordinator.setReconnectHold(false);
        assertFalse(coordinator.effectivePaused());
    }

    @Test
    void aSessionResetClearsTheReconnectHoldWithEverythingElse() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setReconnectHold(true);

        coordinator.reset();

        assertFalse(coordinator.reconnectHold());
        assertFalse(coordinator.effectivePaused());
    }

    // ---- Phase 25: allowGuestPause + global any-player pause & fast-forward toggle ----------------

    @Test
    void allowGuestPauseFalseIgnoresGuestKeyPauseButKeepsScreenCombatAndReconnectPauses() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setAllowGuestPause(false);

        coordinator.applyGuestKeyPauseIntent(true, 1L);
        assertFalse(coordinator.effectivePaused(), "manual guest pause is ignored when disallowed");

        coordinator.applyGuestScreenPauseIntent(true, 2L);
        assertTrue(coordinator.effectivePaused(), "screen pause is never gated by allowGuestPause");

        coordinator.applyGuestScreenPauseIntent(false, 3L);
        coordinator.setEitherInCombat(true);
        assertTrue(coordinator.effectivePaused(), "combat pause is never gated");

        coordinator.setEitherInCombat(false);
        coordinator.setReconnectHold(true);
        assertTrue(coordinator.effectivePaused(), "reconnect hold is never gated");
    }

    @Test
    void guestUnpauseToggleClearsHostManualPauseWhenAllowedButNotScreenOrCombat() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setHostPauseIntent(true);
        assertTrue(coordinator.effectivePaused());

        assertTrue(coordinator.applyGuestKeyPauseToggle("guest-1", false, 1L));
        assertFalse(coordinator.hostPauseIntent());
        assertFalse(coordinator.effectivePaused());

        // When disallowed, guest cannot unpause host manual pause either.
        coordinator.setAllowGuestPause(false);
        coordinator.setHostPauseIntent(true);
        assertTrue(coordinator.applyGuestKeyPauseToggle("guest-1", false, 2L));
        assertTrue(coordinator.hostPauseIntent());
        assertTrue(coordinator.effectivePaused());

        // Even when allowed, guest key unpause never clears combat or screen holds.
        coordinator.setAllowGuestPause(true);
        coordinator.applyGuestScreenPauseIntent("guest-2", true, 1L);
        assertTrue(coordinator.applyGuestKeyPauseToggle("guest-1", false, 3L));
        assertFalse(coordinator.hostPauseIntent());
        assertTrue(coordinator.guestScreenPauseIntent());
        assertTrue(coordinator.effectivePaused());
    }

    @Test
    void anyPlayerCanToggleGlobalFastForwardDirectlyWithoutConfirmation() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();

        // Guest presses Shift while observing 1x -> desired is true, host applies immediately.
        coordinator.setObservedFastForward(false);
        coordinator.recordGuestFastForwardKeyPress();
        assertTrue(coordinator.consumeGuestFastForwardKeyPress());
        assertFalse(coordinator.consumeGuestFastForwardKeyPress());
        assertTrue(coordinator.desiredFastForward());

        assertTrue(coordinator.applyGuestFastForwardIntent("guest-1", true, 1L));
        assertTrue(coordinator.effectiveFastForward());

        // Host presses Shift while observing 2x -> toggles off immediately.
        coordinator.setObservedFastForward(true);
        coordinator.onHostFastForwardKey();
        assertFalse(coordinator.effectiveFastForward());

        // Stale seq is ignored.
        assertFalse(coordinator.applyGuestFastForwardIntent("guest-1", true, 1L));
        assertFalse(coordinator.effectiveFastForward());

        // Reconnect hold clears fast-forward; shared pause does not.
        assertTrue(coordinator.applyGuestFastForwardIntent("guest-1", true, 2L));
        coordinator.setHostPauseIntent(true);
        assertTrue(coordinator.effectiveFastForward(), "FF survives a shared pause");
        coordinator.setReconnectHold(true);
        assertFalse(coordinator.effectiveFastForward(), "reconnect hold clears FF");
    }

    @Test
    void ffIntentMessageRoundTrips() {
        CoopMessages.Message message = CoopMessages.ffIntent("session-z", 5L, 8000L, true, 12L);
        CoopMessages.Message decoded = CoopMessages.decode(CoopMessages.encode(message));

        assertEquals(CoopMessages.Type.FF_INTENT, decoded.type());
        assertEquals("session-z", decoded.sessionId());
        assertEquals("true", CoopMessages.requiredPayloadString(decoded, "fastForward"));
        assertEquals(12L, CoopMessages.requiredPayloadLong(decoded, "intentSeq"));
    }

    @Test
    void liveWorldInCombatKeepsWorldUnpausedAndDisablesFastForward() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setLiveWorldInCombat(true);
        assertTrue(coordinator.applyGuestFastForwardIntent("guest-1", true, 1L));
        assertTrue(coordinator.effectiveFastForward());

        coordinator.setEitherInCombat(true);
        assertFalse(coordinator.effectivePaused(),
                "Bannerlord-style live combat mode must not pause the campaign world");
        assertFalse(coordinator.effectiveFastForward(),
                "fast-forward must be blocked while any player is in combat");

        // Trying to enable FF during combat is refused cleanly
        coordinator.setObservedFastForward(false);
        coordinator.onHostFastForwardKey();
        assertFalse(coordinator.effectiveFastForward());
        assertTrue(coordinator.applyGuestFastForwardIntent("guest-1", true, 2L));
        assertFalse(coordinator.effectiveFastForward());

        // Leaving combat restores ability to fast-forward
        coordinator.setEitherInCombat(false);
        assertTrue(coordinator.applyGuestFastForwardIntent("guest-1", true, 3L));
        assertTrue(coordinator.effectiveFastForward());
    }

    // ---- the screen heartbeat and the abandoned-pause release -------------------------------------

    @Test
    void anUnchangedScreenLevelIsRepeatedOncePerSecondNotOncePerFrame() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();

        assertTrue(coordinator.updateGuestScreenLevel(true));
        assertTrue(coordinator.guestScreenIntentDue(0L), "a changed level goes out at once");
        coordinator.markGuestScreenLevelSent(0L);

        int sends = 0;
        // Sixty frames of one second: the level has not changed, and the second has not elapsed.
        for (long t = 16L; t < 1000L; t += 16L) {
            if (coordinator.guestScreenIntentDue(t)) {
                sends++;
                coordinator.markGuestScreenLevelSent(t);
            }
        }
        assertEquals(0, sends, "being asked every frame must not put a frame on the wire");

        // Three seconds of frames: one repeat per second, and the repeats are what heals a desync.
        for (long t = 1000L; t < 4000L; t += 16L) {
            if (coordinator.guestScreenIntentDue(t)) {
                sends++;
                coordinator.markGuestScreenLevelSent(t);
            }
        }
        assertEquals(3, sends);
    }

    @Test
    void aLevelThatWasNeverSentIsNotRepeatedUntilItChanges() {
        // A session that starts with nothing open must send nothing, exactly as before the heartbeat:
        // the first frame of a fresh guest is not news.
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        assertFalse(coordinator.guestScreenIntentDue(0L));
        assertFalse(coordinator.guestScreenIntentDue(10_000L));

        assertTrue(coordinator.updateGuestScreenLevel(true));
        assertTrue(coordinator.guestScreenIntentDue(10_000L), "opening a screen is news");
    }

    @Test
    void aResumeRepeatsTheCurrentLevelEvenThoughItDidNotChange() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.updateGuestScreenLevel(true);
        coordinator.markGuestScreenLevelSent(1000L);
        assertFalse(coordinator.guestScreenIntentDue(1000L));

        // The host forgot every intent it held, so "unchanged here" has still never reached it.
        coordinator.resetGuestScreenIntentBookkeeping();
        assertTrue(coordinator.guestScreenIntentDue(1000L));

        coordinator.markGuestScreenLevelSent(1000L);
        assertFalse(coordinator.guestScreenIntentDue(1100L), "once, not once per frame");
    }

    @Test
    void aRepeatedScreenLevelAppliesIdempotently() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();

        // The same level three times with increasing seqs: the host's state must not move, and the
        // explanation must ride along so the HUD keeps naming the right screen.
        assertTrue(coordinator.applyGuestScreenPauseIntent("guest-1", true, 1L, "COMBAT", "Pirate"));
        assertTrue(coordinator.applyGuestScreenPauseIntent("guest-1", true, 2L, "COMBAT", "Pirate"));
        assertTrue(coordinator.applyGuestScreenPauseIntent("guest-1", true, 3L, "COMBAT", "Pirate"));

        assertTrue(coordinator.guestScreenPauseIntent());
        assertTrue(coordinator.effectivePaused());
        assertEquals("guest-1", coordinator.guestScreenSenderId());
        assertEquals("COMBAT", coordinator.guestScreenReason());
        assertEquals("Pirate", coordinator.guestScreenTarget());

        // A change of reason is applied just as idempotently, and the release clears the description.
        assertTrue(coordinator.applyGuestScreenPauseIntent("guest-1", true, 4L, "TRADE", "Jangala"));
        assertEquals("TRADE", coordinator.guestScreenReason());
        assertEquals("Jangala", coordinator.guestScreenTarget());
        assertTrue(coordinator.applyGuestScreenPauseIntent("guest-1", false, 5L, "TRADE", "Jangala"));
        assertFalse(coordinator.guestScreenPauseIntent());
        assertEquals("", coordinator.guestScreenReason(), "the explanation dies with the pause");
        assertEquals("", coordinator.guestScreenTarget());
        assertFalse(coordinator.effectivePaused());
    }

    @Test
    void aStaleRepeatedIntentIsStillIgnored() {
        // The heartbeat increments the seq; a duplicate delivered twice by the transport must not.
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        assertTrue(coordinator.applyGuestScreenPauseIntent("guest-1", true, 7L, "DIALOG", "Barrow"));
        assertFalse(coordinator.applyGuestScreenPauseIntent("guest-1", false, 7L, "DIALOG", "Barrow"));
        assertTrue(coordinator.guestScreenPauseIntent());
    }

    @Test
    void theLocationRidesTheScreenIntentAndDiesWithIt() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();

        assertTrue(coordinator.applyGuestScreenPauseIntent("guest-1", true, 1L,
                "SCREEN", "FLEET", "system:Al Gebbar"));
        assertEquals("system:Al Gebbar", coordinator.guestScreenPlace());

        // A later heartbeat at a station moves the place with the reason, not independently of it.
        assertTrue(coordinator.applyGuestScreenPauseIntent("guest-1", true, 2L,
                "TRADE", "Kumovskaya Verf", "station:Kumovskaya Verf"));
        assertEquals("station:Kumovskaya Verf", coordinator.guestScreenPlace());
        assertEquals("TRADE", coordinator.guestScreenReason());

        // An older peer's frame carries no place; it must clear the previous one rather than leave a
        // stale system attached to a new pause.
        assertTrue(coordinator.applyGuestScreenPauseIntent("guest-1", true, 3L, "KEY", ""));
        assertEquals("", coordinator.guestScreenPlace());

        assertTrue(coordinator.applyGuestScreenPauseIntent("guest-1", true, 4L,
                "KEY", "", "hyperspace"));
        assertEquals("hyperspace", coordinator.guestScreenPlace());
        assertTrue(coordinator.applyGuestScreenPauseIntent("guest-1", false, 5L,
                "KEY", "", "hyperspace"));
        assertEquals("", coordinator.guestScreenPlace(), "the place dies with the pause");
    }

    @Test
    void forceClearingOneGuestAlsoClearsItsPlace() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.applyGuestScreenPauseIntent("guest-1", true, 1L,
                "SCREEN", "FLEET", "system:Corvus");
        coordinator.forceClearGuestScreenPauseIntent("guest-1");
        assertEquals("", coordinator.guestScreenPlace());
        assertFalse(coordinator.guestScreenPauseIntent());
    }

    @Test
    void theAbandonedPauseDecisionNeedsBothTheScreenHoldAndTheSilence() {
        assertFalse(CoopSharedPauseCoordinator.shouldReleaseAbandonedScreenPause(false, 60_000L),
                "nobody is on a screen, so there is nothing to release");
        assertFalse(CoopSharedPauseCoordinator.shouldReleaseAbandonedScreenPause(true, 0L),
                "a guest that just spoke is alive");
        assertFalse(CoopSharedPauseCoordinator.shouldReleaseAbandonedScreenPause(true,
                CoopSharedPauseCoordinator.ABANDONED_SCREEN_PAUSE_MILLIS - 1L));
        assertTrue(CoopSharedPauseCoordinator.shouldReleaseAbandonedScreenPause(true,
                CoopSharedPauseCoordinator.ABANDONED_SCREEN_PAUSE_MILLIS));
        assertTrue(CoopSharedPauseCoordinator.shouldReleaseAbandonedScreenPause(true, 99_000L));
    }

    @Test
    void theForcedScreenReleaseLeavesTheSequencesSoAnOldFrameCannotResurrectIt() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.applyGuestScreenPauseIntent("guest-1", true, 5L, "SCREEN", "FLEET");

        coordinator.forceClearGuestScreenPauseIntent();

        assertFalse(coordinator.guestScreenPauseIntent());
        assertFalse(coordinator.effectivePaused());
        assertEquals("", coordinator.guestScreenReason());
        // Replaying the very frame that was released is still stale, and a fresh heartbeat re-asserts.
        assertFalse(coordinator.applyGuestScreenPauseIntent("guest-1", true, 5L, "SCREEN", "FLEET"));
        assertFalse(coordinator.guestScreenPauseIntent());
        assertTrue(coordinator.applyGuestScreenPauseIntent("guest-1", true, 6L, "SCREEN", "FLEET"));
        assertTrue(coordinator.guestScreenPauseIntent());
    }

    // ---- the optional explanation on the wire ------------------------------------------------------

    @Test
    void anIntentWithNoExplanationIsByteForByteTheShippedFrame() {
        CoopMessages.Message plain = CoopMessages.pauseIntent(
                "session-z", 4L, 7000L, CoopMessages.PauseSource.SCREEN, true, 11L);
        assertEquals("{\"source\":\"SCREEN\",\"paused\":\"true\",\"intentSeq\":11}",
                plain.payloadJson());

        // A reason of NONE with no target is the same frame again: the field is an addition.
        CoopMessages.Message none = CoopMessages.pauseIntent(
                "session-z", 4L, 7000L, CoopMessages.PauseSource.SCREEN, true, 11L,
                CoopMessages.PauseReason.NONE, "");
        assertEquals(plain.payloadJson(), none.payloadJson());

        // And the older peer's frame decodes with no explanation at all.
        assertEquals(CoopMessages.PauseReason.NONE,
                CoopMessages.parsePauseReason(
                        CoopMessages.payload(plain).optionalString("reason", "")));
    }

    @Test
    void anExplainedIntentCarriesTheReasonAndTheTarget() {
        CoopMessages.Message message = CoopMessages.pauseIntent(
                "session-z", 4L, 7000L, CoopMessages.PauseSource.SCREEN, true, 11L,
                CoopMessages.PauseReason.COMBAT, "Пиратский крейсер");
        CoopMessages.Message decoded = CoopMessages.decode(CoopMessages.encode(message));

        CoopMessages.Payload payload = CoopMessages.payload(decoded);
        assertEquals("COMBAT", payload.requiredString("reason"));
        assertEquals("Пиратский крейсер", payload.requiredString("target"));
        assertEquals(CoopMessages.PauseReason.COMBAT, CoopMessages.parsePauseReason(
                payload.optionalString("reason", "")));

        // A blank target is not sent at all rather than sent empty.
        CoopMessages.Message bare = CoopMessages.pauseIntent(
                "session-z", 4L, 7000L, CoopMessages.PauseSource.SCREEN, true, 11L,
                CoopMessages.PauseReason.KEY, "   ");
        assertEquals("{\"source\":\"SCREEN\",\"paused\":\"true\",\"intentSeq\":11,\"reason\":\"KEY\"}",
                bare.payloadJson());
    }

    @Test
    void anUnknownReasonFromANewerPeerDecodesAsNoExplanation() {
        assertEquals(CoopMessages.PauseReason.NONE, CoopMessages.parsePauseReason(null));
        assertEquals(CoopMessages.PauseReason.NONE, CoopMessages.parsePauseReason("  "));
        assertEquals(CoopMessages.PauseReason.NONE, CoopMessages.parsePauseReason("TACTICAL_MAP"));
        assertEquals(CoopMessages.PauseReason.TRADE, CoopMessages.parsePauseReason(" trade "));
    }
}
