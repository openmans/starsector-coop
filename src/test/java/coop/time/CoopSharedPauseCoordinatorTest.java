package coop.time;

import coop.net.CoopMessages;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoopSharedPauseCoordinatorTest {

    @Test
    void effectivePausedIsOrOfHostGuestKeyGuestScreenAndClusterIntents() {
        for (int mask = 0; mask < 16; mask++) {
            boolean host = (mask & 1) != 0;
            boolean key = (mask & 2) != 0;
            boolean screen = (mask & 4) != 0;
            boolean cluster = (mask & 8) != 0;

            CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
            coordinator.setHostPauseIntent(host);
            // Distinct, increasing seqs so both guest intents are applied (last-writer-wins debounce).
            coordinator.applyGuestKeyPauseIntent(key, 1L);
            coordinator.applyGuestScreenPauseIntent(screen, 2L);
            if (cluster) {
                coordinator.applyClusterPauseIntent("guest-b", true, 3L, "core:jangala");
            }

            boolean expected = host || key || screen || cluster;
            assertEquals(expected, coordinator.effectivePaused(),
                    "host=" + host + " key=" + key + " screen=" + screen + " cluster=" + cluster);
        }
    }

    /**
     * R13 invariant 2: a fight is not an ask. The world keeps ticking while anybody is in combat -
     * for both values of {@code coop.liveWorldInCombat}, which is why the option is now only stored.
     */
    @Test
    void combatNeverPausesTheWorldWhateverLiveWorldInCombatSays() {
        for (boolean liveWorldInCombat : new boolean[]{true, false}) {
            CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
            coordinator.setLiveWorldInCombat(liveWorldInCombat);
            coordinator.setEitherInCombat(true);

            assertTrue(coordinator.eitherInCombat(), "the fact is still tracked");
            assertFalse(coordinator.effectivePaused(),
                    "combat must not stop the world, liveWorldInCombat=" + liveWorldInCombat);
            assertFalse(coordinator.effectiveFastForward(),
                    "and fast-forward stays refused while a player fights");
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

    /**
     * R13 live test: «паузу должен снять любой, принудительно». A release is a release - it lifts the
     * other side's hold too, including the bridge's screen-shaped lever, which since R13 is the only
     * thing still travelling as a screen intent.
     */
    @Test
    void hostReleaseLiftsTheGuestsHoldIncludingTheBridgeLever() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.applyGuestKeyPauseIntent(true, 1L);
        coordinator.applyGuestScreenPauseIntent(true, 2L);
        coordinator.applyClusterPauseIntent("guest-a", true, 3L, null, true);
        coordinator.setObservedPaused(true);

        coordinator.onHostPauseKey();

        assertFalse(coordinator.hostPauseIntent());
        assertFalse(coordinator.guestKeyPauseIntent());
        assertFalse(coordinator.guestScreenPauseIntent());
        assertFalse(coordinator.effectivePaused());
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

    /**
     * R13 wire shape: the cluster key is a TAIL optional field, so a frame without one is
     * byte-for-byte what the pre-R13 protocol sent - which is exactly what an older peer keeps
     * receiving from a newer build that has nothing to stamp.
     */
    @Test
    void theClusterKeyIsAnOptionalTailFieldOnPauseIntent() {
        CoopMessages.Message plain = CoopMessages.pauseIntent("session-z", 4L, 7000L,
                CoopMessages.PauseSource.KEY, true, 11L,
                CoopMessages.PauseReason.KEY, "", "system:corvus");
        CoopMessages.Message stamped = CoopMessages.pauseIntent("session-z", 4L, 7000L,
                CoopMessages.PauseSource.KEY, true, 11L,
                CoopMessages.PauseReason.KEY, "", "system:corvus", "place:corvus");

        assertFalse(CoopMessages.encode(plain).contains("clusterKey"),
                "an unstamped intent must not grow a field: " + CoopMessages.encode(plain));
        assertEquals("", CoopMessages.payload(plain).optionalString("clusterKey", ""));

        assertEquals("place:corvus", CoopMessages.payload(
                CoopMessages.decode(CoopMessages.encode(stamped))).optionalString("clusterKey", ""));
        assertTrue(CoopMessages.encode(stamped).contains("clusterKey"),
                "the key is in the body: " + CoopMessages.encode(stamped));
        assertTrue(CoopMessages.encode(stamped).indexOf("clusterKey")
                        > CoopMessages.encode(stamped).indexOf("where"),
                "and it is appended after the R8.5 location field: " + CoopMessages.encode(stamped));

        // A blank key is the same as none at all: what a client with no sector produces.
        assertEquals(CoopMessages.encode(plain), CoopMessages.encode(CoopMessages.pauseIntent(
                "session-z", 4L, 7000L, CoopMessages.PauseSource.KEY, true, 11L,
                CoopMessages.PauseReason.KEY, "", "system:corvus", "  ")));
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
    void allowGuestPauseFalseIgnoresGuestKeyPauseButKeepsScreenClusterAndReconnectPauses() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setAllowGuestPause(false);

        coordinator.applyGuestKeyPauseIntent(true, 1L);
        assertFalse(coordinator.effectivePaused(), "manual guest pause is ignored when disallowed");

        coordinator.applyGuestScreenPauseIntent(true, 2L);
        assertTrue(coordinator.effectivePaused(), "screen pause is never gated by allowGuestPause");

        coordinator.applyGuestScreenPauseIntent(false, 3L);
        // The policy gate for an R13 press lives in the pump, which knows whether the frame was a
        // manual press (gated) or the bridge lever (exempt); at this level a cluster intent applies.
        coordinator.applyClusterPauseIntent("guest-1", true, 4L, "core:jangala");
        assertTrue(coordinator.effectivePaused(), "a cluster press is always applied by the host");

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
    void fastForwardIsRefusedDuringCombatAndComesBackAfterIt() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        assertTrue(coordinator.applyGuestFastForwardIntent("guest-1", true, 1L));
        assertTrue(coordinator.effectiveFastForward());

        coordinator.setEitherInCombat(true);
        assertFalse(coordinator.effectivePaused(),
                "R13: combat no longer pauses the campaign world");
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

    // ---- R13: pause by cluster --------------------------------------------------------------------

    /**
     * R13, second live run: the host pressed pause in hyperspace and the guest, sitting in a system,
     * froze with him. The press is scoped to the cluster it was cast in.
     */
    /**
     * R13 live requirement 0.1.D, "паузу должен снять любой, принудительно": a press by either player
     * while the world is already paused lifts every hold, including the other side's. Nothing about
     * this path had a test.
     */
    @Test
    void aReleaseLiftsEveryHoldIncludingTheOtherSides() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setAllowGuestPause(true);
        coordinator.setLocalClusterKey("core:jangala");
        coordinator.setHostPauseIntent(true, "core:jangala");
        coordinator.applyGuestKeyPauseIntent("guest-a", true, 1L);
        coordinator.applyGuestScreenPauseIntent("guest-a", true, 2L);
        coordinator.applyClusterPauseIntent("guest-a", true, 3L, "core:jangala");
        assertTrue(coordinator.effectivePaused(), "all holds are on");

        coordinator.forceReleaseAllPauses();

        assertFalse(coordinator.effectivePaused(), "a release wins over every hold");
        assertFalse(coordinator.hostPauseIntent());
        assertEquals(null, coordinator.hostPauseClusterKey(), "the stamp goes with the intent");
        assertFalse(coordinator.guestKeyPauseIntent());
        assertFalse(coordinator.guestScreenPauseIntent());
    }

    @Test
    void theHostsPressWhilePausedIsAReleaseNotASecondPause() {
        // The player cannot press "pause" again to mean pause: with the world already stopped, his
        // press is the only gesture that can un-stick a partner's hold.
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setAllowGuestPause(true);
        coordinator.applyGuestKeyPauseIntent("guest-a", true, 1L);
        coordinator.setObservedPaused(true);

        coordinator.onHostPauseKey();

        assertFalse(coordinator.effectivePaused(), "his press lifted the guest's hold");
        assertFalse(coordinator.hostPauseIntent(), "and did not add a pause of his own");
    }

    @Test
    void aFrameFromBeforeTheReleaseCannotResurrectIt() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setAllowGuestPause(true);
        coordinator.applyGuestKeyPauseIntent("guest-a", true, 5L);
        coordinator.forceReleaseAllPauses();

        assertFalse(coordinator.applyGuestKeyPauseIntent("guest-a", true, 5L),
                "the same seq is refused after the release");
        assertFalse(coordinator.effectivePaused(), "so the old frame cannot bring the pause back");
        assertTrue(coordinator.applyGuestKeyPauseIntent("guest-a", true, 6L),
                "a genuinely new press is still accepted");
        assertTrue(coordinator.effectivePaused());
    }

    @Test
    void theHostsPressOnlyHoldsInTheClusterHePressedIn() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setLocalClusterKey("place:corvus");
        coordinator.onHostPauseKey();

        assertTrue(coordinator.effectivePaused(), "he pressed here, so here it holds");
        assertTrue(coordinator.hostPauseIntent(), "the press itself is still his");

        coordinator.setLocalClusterKey("coop:a,b");
        assertFalse(coordinator.effectivePaused(),
                "a press cast in a system must not freeze hyperspace");
        assertTrue(coordinator.hostPauseIntent(), "moving does not silently drop his pause");

        coordinator.setLocalClusterKey("place:corvus");
        assertTrue(coordinator.effectivePaused(), "back where he pressed, it still holds");
    }

    @Test
    void anUnscopedHostPressHoldsEverywhere() {
        // Pre-R13 callers and the tests above hand the coordinator a bare boolean: no scoping.
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setHostPauseIntent(true);
        coordinator.setLocalClusterKey("coop:a,b");
        assertEquals(null, coordinator.hostPauseClusterKey(),
                "an unscoped press must not be stamped by a later cluster change");
        assertTrue(coordinator.effectivePaused());
    }

    @Test
    void aScopedPressSurvivesASecondUnscopedOneWithoutTheOldCluster()
            throws Exception {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setLocalClusterKey("place:corvus");
        coordinator.onHostPauseKey();
        coordinator.setHostPauseIntent(false);
        coordinator.setHostPauseIntent(true);

        coordinator.setLocalClusterKey("coop:a,b");
        assertTrue(coordinator.effectivePaused(),
                "the second press was unscoped, so it holds in every cluster");
    }

    @Test
    void anExplicitClusterIntentPausesAndIsReleasedByItsOwner() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setLocalClusterKey("core:jangala");

        assertFalse(coordinator.effectivePaused());
        assertTrue(coordinator.applyClusterPauseIntent("guest-a", true, 1L, "core:jangala"));
        assertTrue(coordinator.effectivePaused(), "an explicit press stops the world");
        assertTrue(coordinator.pausedForCluster("core:jangala"));

        assertTrue(coordinator.applyClusterPauseIntent("guest-a", false, 2L, "core:jangala"));
        assertFalse(coordinator.effectivePaused(), "and the same player's release lets it go");
        assertFalse(coordinator.clusterPauseHeld());
    }

    @Test
    void twoClustersNeverSeeEachOthersPause() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setLocalClusterKey("cluster-a");

        assertTrue(coordinator.applyClusterPauseIntent("guest-a", true, 1L, "cluster-a"));
        assertTrue(coordinator.pausedForCluster("cluster-a"));
        assertTrue(coordinator.effectivePaused());

        // Cluster B has nobody holding it: the same coordinator, asked about the other side of the
        // map, answers no.
        assertFalse(coordinator.pausedForCluster("cluster-b"));
        assertFalse(coordinator.pausedForCluster("cluster-c"));

        // ...and the comparison is on the key, not on the sender.
        assertTrue(coordinator.applyClusterPauseIntent("guest-b", true, 3L, "cluster-a"),
                "a second player in my own cluster applies normally");
        assertTrue(coordinator.applyClusterPauseIntent("guest-a", false, 4L, "cluster-a"));
        assertTrue(coordinator.effectivePaused(),
                "the cluster stays stopped while anyone in it still holds it");
    }

    @Test
    void anIntentCastInAnotherClusterIsRefusedOutright() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setLocalClusterKey("cluster-a");

        assertFalse(coordinator.applyClusterPauseIntent("guest-b", true, 1L, "cluster-b"),
                "somebody else's cluster pressing pause is not our news");
        assertFalse(coordinator.effectivePaused());
        assertFalse(coordinator.clusterPauseHeld());
        assertFalse(coordinator.pausedForCluster("cluster-a"));

        // And a release from that cluster must not be able to lift the one we do hold.
        assertTrue(coordinator.applyClusterPauseIntent("guest-a", true, 2L, "cluster-a"));
        assertFalse(coordinator.applyClusterPauseIntent("guest-b", false, 3L, "cluster-b"));
        assertTrue(coordinator.effectivePaused());
    }

    @Test
    void leavingTheClusterDropsThePauseAndTheLocalLatch() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setLocalPlayerId("guest-a");
        coordinator.setLocalClusterKey("cluster-a");
        coordinator.setLocalClusterPauseLatch(true);
        assertTrue(coordinator.applyClusterPauseIntent("guest-a", true, 1L, "cluster-a"));
        assertTrue(coordinator.effectivePaused());
        assertTrue(coordinator.localClusterPauseLatch());

        // The player drops out of the cluster (jump, gate, disconnect): its claim goes with it, so
        // "the world froze and there is no way out" cannot happen.
        assertTrue(coordinator.releaseFromCluster("guest-a"));
        assertFalse(coordinator.effectivePaused());
        assertFalse(coordinator.clusterPauseHeld());
        assertFalse(coordinator.localClusterPauseLatch(), "the latch is cleared with the intent");

        // The seq watermark survives, so a frame already in flight cannot resurrect what was just
        // released.
        assertFalse(coordinator.applyClusterPauseIntent("guest-a", true, 1L, "cluster-a"),
                "the pre-departure frame is stale, not news");
        assertFalse(coordinator.effectivePaused());

        // Releasing a player with nothing held reports false, so a caller can tell it was a no-op.
        assertFalse(coordinator.releaseFromCluster("guest-a"));
    }

    @Test
    void someoneElsesLatchIsNotClearedWhenAnotherPlayerLeaves() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setLocalPlayerId("guest-a");
        coordinator.setLocalClusterKey("cluster-a");
        coordinator.setLocalClusterPauseLatch(true);
        assertTrue(coordinator.applyClusterPauseIntent("guest-b", true, 1L, "cluster-a"));

        assertTrue(coordinator.releaseFromCluster("guest-b"));
        assertTrue(coordinator.localClusterPauseLatch(),
                "my own request is mine; the other player's departure does not release it");
        assertFalse(coordinator.clusterPauseHeld(), "but his intent is gone");
    }

    @Test
    void changingClusterDropsTheIntentsLeftBehind() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setLocalClusterKey("cluster-a");
        assertTrue(coordinator.applyClusterPauseIntent("guest-a", true, 1L, "cluster-a"));
        assertTrue(coordinator.effectivePaused());

        // The player jumps out of the cell: the pause it cast in the old cluster no longer applies.
        coordinator.setLocalClusterKey("cluster-b");
        assertFalse(coordinator.effectivePaused());
        assertFalse(coordinator.clusterPauseHeld());
        assertFalse(coordinator.pausedForCluster("cluster-a"),
                "the old cluster's intent is dropped, not merely ignored");

        // Back in the old cluster, the claim is not silently resurrected: a fresh press is needed.
        coordinator.setLocalClusterKey("cluster-a");
        assertFalse(coordinator.effectivePaused());

        // Turning clustering off entirely keeps whatever is stamped, exactly as one cluster would.
        coordinator.setLocalClusterKey(null);
        assertTrue(coordinator.applyClusterPauseIntent("guest-b", true, 3L, "cluster-z"),
                "with no local cluster there is nothing to refuse it against");
        assertTrue(coordinator.effectivePaused());
        assertTrue(coordinator.pausedForCluster("cluster-z"));
    }

    @Test
    void aNullClusterKeyKeepsThePreR13ScreenBehaviour() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();

        // No cluster to name: the intent is the old screen intent, with the old term and the old
        // queries answering for it.
        assertTrue(coordinator.applyClusterPauseIntent("guest", true, 1L));
        assertTrue(coordinator.guestScreenPauseIntent());
        assertFalse(coordinator.clusterPauseHeld());
        assertTrue(coordinator.effectivePaused());
        assertTrue(coordinator.pausedForCluster(null), "null asks the pre-R13 question");

        assertTrue(coordinator.applyClusterPauseIntent("guest", false, 2L));
        assertFalse(coordinator.effectivePaused());
        assertFalse(coordinator.guestScreenPauseIntent());
    }

    @Test
    void clusterIntentsShareThePerSenderSeqWatermark() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setLocalClusterKey("cluster-a");

        assertTrue(coordinator.applyClusterPauseIntent("guest-a", true, 5L, "cluster-a"));
        assertFalse(coordinator.applyClusterPauseIntent("guest-a", false, 5L, "cluster-a"),
                "a repeated seq is stale, whatever the cluster");
        assertFalse(coordinator.applyClusterPauseIntent("guest-a", false, 4L, "cluster-a"));
        assertTrue(coordinator.effectivePaused());
        assertTrue(coordinator.applyClusterPauseIntent("guest-a", false, 6L, "cluster-a"));
        assertFalse(coordinator.effectivePaused());
    }

    @Test
    void aSessionResetClearsClusterStateWithEverythingElse() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setLocalPlayerId("guest-a");
        coordinator.setLocalClusterKey("cluster-a");
        coordinator.setLocalClusterPauseLatch(true);
        coordinator.applyClusterPauseIntent("guest-a", true, 1L, "cluster-a");

        coordinator.reset();

        assertFalse(coordinator.clusterPauseHeld());
        assertFalse(coordinator.localClusterPauseLatch());
        assertEquals("", coordinator.localClusterKey());
        assertEquals("", coordinator.localPlayerId());
        assertFalse(coordinator.effectivePaused());
    }

    @Test
    void aDepartedGuestTakesItsClusterIntentWithIt() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setLocalClusterKey("cluster-a");
        coordinator.applyClusterPauseIntent("guest-a", true, 1L, "cluster-a");
        assertTrue(coordinator.effectivePaused());

        coordinator.removeGuest("guest-a");

        assertFalse(coordinator.effectivePaused(),
                "a guest the session dropped cannot keep the world frozen");
    }

    /**
     * R13, first live bug: the guest's once-a-second screen heartbeat is a level meaning "no screen".
     * It used to clear the guest's own explicit press about a second after it was applied, so the
     * host saw a pause that vanished by itself. The heartbeat may only clear its own kind.
     */
    @Test
    void aScreenHeartbeatDoesNotClearAnExplicitPress() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setLocalClusterKey("place:corvus");

        assertTrue(coordinator.applyClusterPauseIntent("guest-a", true, 1L, "place:corvus", true));
        assertTrue(coordinator.pausedForCluster("place:corvus"));

        // The heartbeat arrives a second later saying "I have no screen open". It must not lift it.
        assertTrue(coordinator.applyClusterPauseIntent("guest-a", false, 2L, "place:corvus", false));
        assertTrue(coordinator.pausedForCluster("place:corvus"));

        // Only the press itself lifts it.
        assertTrue(coordinator.applyClusterPauseIntent("guest-a", false, 3L, "place:corvus", true));
        assertFalse(coordinator.pausedForCluster("place:corvus"));
    }

    /** The heartbeat still clears an intent of its own kind, so the bridge lever keeps working. */
    @Test
    void aScreenHeartbeatStillClearsItsOwnLevel() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setLocalClusterKey("place:corvus");

        assertTrue(coordinator.applyClusterPauseIntent("guest-a", true, 1L, "place:corvus", false));
        assertTrue(coordinator.pausedForCluster("place:corvus"));
        assertTrue(coordinator.applyClusterPauseIntent("guest-a", false, 2L, "place:corvus", false));
        assertFalse(coordinator.pausedForCluster("place:corvus"));
    }

    /**
     * R13 parity (live test): the host's own press is a cluster press. Host in hyperspace, guest in a
     * system - the host's pause must not reach the guest, and vice versa.
     */
    @Test
    void theHostsPressIsScopedToItsCluster() {
        CoopSharedPauseCoordinator coordinator = new CoopSharedPauseCoordinator();
        coordinator.setLocalClusterKey("hyper:a");
        coordinator.onHostPauseKey();
        assertTrue(coordinator.effectivePaused());

        coordinator.setLocalClusterKey("place:corvus");
        assertFalse(coordinator.effectivePaused());

        coordinator.setLocalClusterKey("hyper:a");
        assertTrue(coordinator.effectivePaused());
    }
}
