package coop.time;

import java.util.HashMap;
import java.util.Map;

/**
 * Shared pause and fast-forward coordinator (Phases 11, 25, 27).
 *
 * <p><b>Authority model.</b> The host is authoritative. It tracks pause intents across the host and
 * every connected guest (Phase 27 multi-guest ready) and computes the effective pause as their OR:
 * <pre>effectivePaused = hostPauseIntent || (allowGuestPause &amp;&amp; anyGuestKeyPause)
 *                       || anyGuestScreenPause || eitherInCombat || reconnectHold</pre>
 * The host applies {@code effectivePaused} to its {@code Sector} clock and {@code effectiveFastForward}
 * to {@code CampaignState.fastForward}; both ride {@code TIME_SNAPSHOT} to every guest.
 *
 * <p><b>Global control by any player (Phase 25).</b> Both manual pause (when {@code allowGuestPause}
 * is {@code true}) and fast-forward work the same way: any player pressing Spacebar or Shift toggles
 * the global state against what they currently observe, with no confirmation wait. Screen pauses,
 * combat pauses, and reconnect holds remain non-overridable correctness holds.
 */
public final class CoopSharedPauseCoordinator {

    private static final String DEFAULT_GUEST_KEY = "guest";

    /**
     * How often an unchanged guest screen level is put back on the wire.
     *
     * <p>Screen intents used to be edge-triggered: one "screen open" and one "screen closed" for the
     * whole visit. One lost or one missed "closed" then held the host's world paused forever, with
     * nothing on either screen able to say why — the exact stuck state live testing found. A repeat
     * of the current level every second makes any desync self-heal within a second, because the host
     * applies the repeat idempotently.
     */
    public static final long SCREEN_INTENT_HEARTBEAT_MILLIS = 1_000L;

    /**
     * How long a guest screen pause may outlive the guest's own messages before the host drops it.
     *
     * <p>With {@link #SCREEN_INTENT_HEARTBEAT_MILLIS} a live guest speaks at least once a second, so
     * ten seconds of silence means the guest is gone or wedged; a pause nobody can release is worse
     * than a pause the guest re-asserts a second later if it turns out to be alive.
     */
    public static final long ABANDONED_SCREEN_PAUSE_MILLIS = 10_000L;

    // ---- Host authority state ----
    private boolean hostPauseIntent;
    private boolean allowGuestPause = true;
    private final Map<String, Boolean> guestKeyPauseIntents = new HashMap<>();
    private final Map<String, Boolean> guestScreenPauseIntents = new HashMap<>();
    /** Optional explanation that rode the guest's last SCREEN intent; cleared with the intent. */
    private final Map<String, String> guestScreenReasons = new HashMap<>();
    private final Map<String, String> guestScreenTargets = new HashMap<>();
    /**
     * R8.5: the holder's location token that rode the same intent ({@code station:X},
     * {@code system:X}, {@code hyperspace}). Cleared with the intent, like the reason and target.
     */
    private final Map<String, String> guestScreenPlaces = new HashMap<>();
    private final Map<String, Long> appliedGuestSeqs = new HashMap<>();
    private boolean eitherInCombat;
    private boolean liveWorldInCombat;
    private boolean reconnectHold;

    // ---- Phase 25: global fast-forward state (any player toggles directly) ----
    private boolean effectiveFastForward;
    private boolean observedFastForward;
    private boolean pendingGuestFfKeyPress;

    // ---- Guest local outgoing state ----
    private boolean guestScreenLevel;
    /** True until the current screen level has been put on the wire at least once. */
    private boolean guestScreenIntentUnsent = true;
    /** Set by {@link #resetGuestScreenIntentBookkeeping()}: the level must go out even unchanged. */
    private boolean guestScreenIntentResendRequested;
    /** When the current level was last sent; the heartbeat is measured from here. */
    private long guestScreenIntentSentAtMillis;
    /** The level that was last sent, so a change is still an immediate send. */
    private boolean guestScreenIntentSentLevel;
    private boolean pendingGuestKeyPress;
    private long localSeqCounter;

    // ---- Shared: the pause state this client currently observes on its own clock ----
    private boolean observedPaused;

    /* ===================== Host side: pause ===================== */

    public synchronized void setAllowGuestPause(boolean allowed) {
        allowGuestPause = allowed;
    }

    public synchronized boolean allowGuestPause() {
        return allowGuestPause;
    }

    public synchronized void setHostPauseIntent(boolean paused) {
        hostPauseIntent = paused;
    }

    /**
     * Host pressed the pause key. Resolved against the observed pause state:
     * running &rarr; assert host pause; paused &rarr; clear host pause and all guests' manual key
     * pauses (never clears screen pauses, combat, or reconnect hold).
     */
    public synchronized void onHostPauseKey() {
        if (observedPaused) {
            hostPauseIntent = false;
            guestKeyPauseIntents.clear();
        } else {
            hostPauseIntent = true;
        }
    }

    public synchronized boolean hostPauseIntent() {
        return hostPauseIntent;
    }

    /** Single-guest compatibility overload. */
    public synchronized boolean applyGuestKeyPauseIntent(boolean paused, long seq) {
        return applyGuestKeyPauseIntent(DEFAULT_GUEST_KEY, paused, seq);
    }

    /**
     * Records a guest's manual key pause intent with per-sender last-writer-wins debounce.
     * Used directly by low-level tests and truth tables without altering {@code hostPauseIntent}.
     */
    public synchronized boolean applyGuestKeyPauseIntent(String senderId, boolean paused, long seq) {
        String key = normalizeSender(senderId);
        if (seq <= appliedGuestSeqs.getOrDefault(key, Long.MIN_VALUE)) {
            return false;
        }
        appliedGuestSeqs.put(key, seq);
        if (paused) {
            guestKeyPauseIntents.put(key, Boolean.TRUE);
        } else {
            guestKeyPauseIntents.remove(key);
        }
        return true;
    }

    /**
     * Production guest pause-key toggle handler: when {@link #allowGuestPause()} is enabled and a
     * guest requests unpause ({@code paused == false}), clears both guest manual pauses and
     * {@code hostPauseIntent} so any player can pause and unpause the shared world equally. Screen
     * pauses, combat, and reconnect holds are never cleared here.
     */
    public synchronized boolean applyGuestKeyPauseToggle(String senderId, boolean paused, long seq) {
        String key = normalizeSender(senderId);
        if (seq <= appliedGuestSeqs.getOrDefault(key, Long.MIN_VALUE)) {
            return false;
        }
        appliedGuestSeqs.put(key, seq);
        if (!allowGuestPause) {
            return true;
        }
        if (paused) {
            guestKeyPauseIntents.put(key, Boolean.TRUE);
        } else {
            guestKeyPauseIntents.clear();
            hostPauseIntent = false;
        }
        return true;
    }

    /** Single-guest compatibility overload. */
    public synchronized boolean applyGuestScreenPauseIntent(boolean paused, long seq) {
        return applyGuestScreenPauseIntent(DEFAULT_GUEST_KEY, paused, seq);
    }

    /** Records a guest's screen-open pause intent with per-sender last-writer-wins debounce. */
    public synchronized boolean applyGuestScreenPauseIntent(String senderId, boolean paused, long seq) {
        return applyGuestScreenPauseIntent(senderId, paused, seq, null, null);
    }

    /**
     * Records a guest's screen-open pause intent, with the optional explanation that rode it.
     *
     * <p><b>Idempotent by construction.</b> The guest repeats its current level once a second
     * (see {@link #SCREEN_INTENT_HEARTBEAT_MILLIS}); every repeat carries a newer {@code seq}, so it
     * is applied, and the only thing it does is set the same boolean and the same two description
     * strings. The effective pause therefore cannot flap, which is what lets the host's feed and HUD
     * key their output on a change of description rather than on every message.
     *
     * @param reason the {@code PAUSE_INTENT} reason token, or null when the frame carried none
     * @param target the named target (fleet, market, tab), or null
     */
    public synchronized boolean applyGuestScreenPauseIntent(String senderId, boolean paused, long seq,
                                                            String reason, String target) {
        return applyGuestScreenPauseIntent(senderId, paused, seq, reason, target, null);
    }

    /**
     * Records a guest's screen-open pause intent with the optional explanation and, since R8.5, the
     * holder's location token.
     *
     * <p>Idempotent by construction. The guest repeats its current level once a second
     * (see {@link #SCREEN_INTENT_HEARTBEAT_MILLIS}); every repeat carries a newer {@code seq}, so it
     * is applied, and the only thing it does is set the same boolean and the same three description
     * strings. The effective pause therefore cannot flap, which is what lets the host's feed and HUD
     * key their output on a change of description rather than on every message.
     *
     * @param reason the {@code PAUSE_INTENT} reason token, or null when the frame carried none
     * @param target the named target (fleet, market, tab), or null
     * @param place  the location token ({@code station:X}, {@code system:X}, {@code hyperspace}), or
     *               null when the sender had nothing to name
     */
    public synchronized boolean applyGuestScreenPauseIntent(String senderId, boolean paused, long seq,
                                                            String reason, String target,
                                                            String place) {
        String key = normalizeSender(senderId);
        if (seq <= appliedGuestSeqs.getOrDefault(key, Long.MIN_VALUE)) {
            return false;
        }
        appliedGuestSeqs.put(key, seq);
        if (paused) {
            guestScreenPauseIntents.put(key, Boolean.TRUE);
            guestScreenReasons.put(key, reason == null ? "" : reason.trim());
            guestScreenTargets.put(key, target == null ? "" : target.trim());
            guestScreenPlaces.put(key, place == null ? "" : place.trim());
        } else {
            guestScreenPauseIntents.remove(key);
            guestScreenReasons.remove(key);
            guestScreenTargets.remove(key);
            guestScreenPlaces.remove(key);
        }
        return true;
    }

    /**
     * The explanation that last rode the held screen pause: reason token first (empty when none),
     * then the first named target. Both are empty whenever no guest is on a screen, so a caller can
     * read them without checking the holder first.
     */
    public synchronized String guestScreenReason() {
        for (String value : guestScreenReasons.values()) {
            if (value != null && !value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    public synchronized String guestScreenTarget() {
        for (String value : guestScreenTargets.values()) {
            if (value != null && !value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    /**
     * R8.5: the location token that last rode the held screen pause, or {@code ""} when the sender
     * named none. Read by the host's banner; the token itself is decoded on the reading side.
     */
    public synchronized String guestScreenPlace() {
        for (String value : guestScreenPlaces.values()) {
            if (value != null && !value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    /** The sender whose screen intent is holding the pause, or {@code ""} when none is. */
    public synchronized String guestScreenSenderId() {
        for (String key : guestScreenPauseIntents.keySet()) {
            if (key != null && !key.isEmpty()) {
                return key;
            }
        }
        return "";
    }

    /** Clears all pause intents and seq watermark belonging to one departing guest (Phase 27). */
    public synchronized void removeGuest(String senderId) {
        String key = normalizeSender(senderId);
        guestKeyPauseIntents.remove(key);
        guestScreenPauseIntents.remove(key);
        guestScreenReasons.remove(key);
        guestScreenTargets.remove(key);
        guestScreenPlaces.remove(key);
        appliedGuestSeqs.remove(key);
    }

    public synchronized boolean guestKeyPauseIntent() {
        return !guestKeyPauseIntents.isEmpty();
    }

    public synchronized boolean guestScreenPauseIntent() {
        return !guestScreenPauseIntents.isEmpty();
    }

    /** Clears all guest seq watermarks (single-guest resume or full reconnect). */
    public synchronized void resetGuestIntentWatermark() {
        appliedGuestSeqs.clear();
    }

    /**
     * Host override: drop every guest's screen pause (and its explanation), keeping the seq
     * watermarks so an older repeated frame cannot resurrect what was just released.
     *
     * <p>Used by the emergency release (a guest that has gone silent) and by the manual "release the
     * partner's pause" control. A guest that is actually still on a screen re-asserts within
     * {@link #SCREEN_INTENT_HEARTBEAT_MILLIS}, which is the right outcome: the release is aimed at a
     * pause nobody is holding any more.
     */
    public synchronized void forceClearGuestScreenPauseIntent() {
        guestScreenPauseIntents.clear();
        guestScreenReasons.clear();
        guestScreenTargets.clear();
        guestScreenPlaces.clear();
    }

    /** Clears one guest's screen pause and explanation without touching its seq watermark. */
    public synchronized void forceClearGuestScreenPauseIntent(String senderId) {
        String key = normalizeSender(senderId);
        guestScreenPauseIntents.remove(key);
        guestScreenReasons.remove(key);
        guestScreenTargets.remove(key);
        guestScreenPlaces.remove(key);
    }

    /**
     * Whether an abandoned guest screen pause should be released: the pause is held by a SCREEN
     * intent and the peer has not sent a single message for longer than the silence threshold.
     *
     * <p>Pure, and static, so the decision is testable without a sector, a socket or a clock.
     *
     * @param guestScreenPauseHeld whether a guest's screen intent is holding the pause
     * @param peerSilenceMillis    how long since any message arrived from the peer, in millis
     */
    public static boolean shouldReleaseAbandonedScreenPause(boolean guestScreenPauseHeld,
                                                            long peerSilenceMillis) {
        return guestScreenPauseHeld && peerSilenceMillis >= ABANDONED_SCREEN_PAUSE_MILLIS;
    }

    /** Clears one guest's seq watermark on that peer's resume (Phase 27). */
    public synchronized void resetGuestIntentWatermark(String senderId) {
        appliedGuestSeqs.remove(normalizeSender(senderId));
    }

    /** Host override: force-clear all guests' manual (key) pauses; never screen pauses. */
    public synchronized void forceClearGuestKeyPauseIntent() {
        guestKeyPauseIntents.clear();
    }

    public synchronized void setEitherInCombat(boolean inCombat) {
        eitherInCombat = inCombat;
        if (inCombat) {
            effectiveFastForward = false;
        }
    }

    public synchronized boolean eitherInCombat() {
        return eitherInCombat;
    }

    public synchronized void setLiveWorldInCombat(boolean live) {
        liveWorldInCombat = live;
    }

    public synchronized boolean liveWorldInCombat() {
        return liveWorldInCombat;
    }

    public synchronized void setReconnectHold(boolean held) {
        reconnectHold = held;
        if (held) {
            effectiveFastForward = false;
        }
    }

    public synchronized boolean reconnectHold() {
        return reconnectHold;
    }

    /** The host-authoritative effective pause: the OR of all active intents. */
    public synchronized boolean effectivePaused() {
        return hostPauseIntent
                || (allowGuestPause && !guestKeyPauseIntents.isEmpty())
                || !guestScreenPauseIntents.isEmpty()
                || (!liveWorldInCombat && eitherInCombat)
                || reconnectHold;
    }

    /* ===================== Phase 25: global fast-forward ===================== */

    /**
     * Host pressed the fast-forward key: immediately toggles global fast-forward against what the
     * host currently observes.
     */
    public synchronized void onHostFastForwardKey() {
        if (eitherInCombat || reconnectHold) {
            effectiveFastForward = false;
            return;
        }
        effectiveFastForward = !observedFastForward;
    }

    /** Single-guest compatibility overload. */
    public synchronized boolean applyGuestFastForwardIntent(boolean fastForward, long seq) {
        return applyGuestFastForwardIntent(DEFAULT_GUEST_KEY, fastForward, seq);
    }

    /**
     * Guest pressed the fast-forward key: immediately applies the requested global fast-forward
     * state with per-sender last-writer-wins debounce (shares the monotonic per-guest seq counter).
     */
    public synchronized boolean applyGuestFastForwardIntent(String senderId, boolean fastForward, long seq) {
        String key = normalizeSender(senderId);
        if (seq <= appliedGuestSeqs.getOrDefault(key, Long.MIN_VALUE)) {
            return false;
        }
        appliedGuestSeqs.put(key, seq);
        effectiveFastForward = !(eitherInCombat || reconnectHold) && fastForward;
        return true;
    }

    public synchronized void setEffectiveFastForward(boolean fastForward) {
        effectiveFastForward = !(eitherInCombat || reconnectHold) && fastForward;
    }

    public synchronized boolean effectiveFastForward() {
        if (eitherInCombat || reconnectHold) {
            return false;
        }
        return effectiveFastForward;
    }

    public synchronized void setObservedFastForward(boolean fastForward) {
        observedFastForward = fastForward;
    }

    public synchronized boolean observedFastForward() {
        return observedFastForward;
    }

    /** Guest pressed Shift (FAST_FORWARD): record edge to be forwarded as {@code FF_INTENT}. */
    public synchronized void recordGuestFastForwardKeyPress() {
        pendingGuestFfKeyPress = true;
    }

    /** Pump: consume a pending guest fast-forward key press (true once per press). */
    public synchronized boolean consumeGuestFastForwardKeyPress() {
        boolean pending = pendingGuestFfKeyPress;
        pendingGuestFfKeyPress = false;
        return pending;
    }

    /** The fast-forward value to send for a Shift press: the opposite of what the guest observes. */
    public synchronized boolean desiredFastForward() {
        return !observedFastForward;
    }

    /* ===================== Guest side: pause ===================== */

    public synchronized void recordGuestPauseKeyPress() {
        pendingGuestKeyPress = true;
    }

    public synchronized boolean consumeGuestKeyPress() {
        boolean pending = pendingGuestKeyPress;
        pendingGuestKeyPress = false;
        return pending;
    }

    public synchronized boolean desiredKeyPause() {
        return !observedPaused;
    }

    public synchronized boolean updateGuestScreenLevel(boolean open) {
        if (open == guestScreenLevel) {
            return false;
        }
        guestScreenLevel = open;
        return true;
    }

    public synchronized boolean guestScreenLevel() {
        return guestScreenLevel;
    }

    /**
     * Whether the current screen level still has to go out this frame: immediately when it changed
     * since the last send, otherwise once every {@link #SCREEN_INTENT_HEARTBEAT_MILLIS}, and once
     * more after {@link #resetGuestScreenIntentBookkeeping()}.
     *
     * <p>Pure w.r.t. the wire: it only reads the send bookkeeping, so the pump can ask it every frame
     * and still emit one message per second instead of sixty. A level that has never been sent is
     * deliberately NOT due: a session starting with nothing open sends nothing, exactly as before the
     * heartbeat existed.
     */
    public synchronized boolean guestScreenIntentDue(long nowMillis) {
        if (guestScreenIntentResendRequested) {
            return true;
        }
        if (guestScreenIntentSentLevel != guestScreenLevel) {
            // A change since the last send is always news — including the very first change of a
            // session, whose "last send" is the level the session started at.
            return true;
        }
        if (guestScreenIntentUnsent) {
            // Nothing has ever been sent and the level is still the one the session started with:
            // a session that begins with nothing open sends nothing, exactly as before the heartbeat.
            return false;
        }
        return nowMillis - guestScreenIntentSentAtMillis >= SCREEN_INTENT_HEARTBEAT_MILLIS;
    }

    /** Records that the current screen level has just been put on the wire. */
    public synchronized void markGuestScreenLevelSent(long nowMillis) {
        guestScreenIntentUnsent = false;
        guestScreenIntentResendRequested = false;
        guestScreenIntentSentAtMillis = nowMillis;
        guestScreenIntentSentLevel = guestScreenLevel;
    }

    /**
     * Forgets the send bookkeeping, so the next frame re-sends whatever the level is.
     *
     * <p>Called on a session resume: the host has forgotten the peer's intents and seq watermark, and
     * a level that "has not changed" from this side has not been delivered to that host at all.
     */
    public synchronized void resetGuestScreenIntentBookkeeping() {
        guestScreenIntentUnsent = true;
        guestScreenIntentResendRequested = true;
        guestScreenIntentSentAtMillis = 0L;
        guestScreenIntentSentLevel = guestScreenLevel;
    }

    public synchronized void setObservedPaused(boolean paused) {
        observedPaused = paused;
    }

    public synchronized boolean observedPaused() {
        return observedPaused;
    }

    public synchronized long nextLocalSeq() {
        return ++localSeqCounter;
    }

    /** Clear all transient intent state on session end so nothing leaks across sessions. */
    public synchronized void reset() {
        hostPauseIntent = false;
        allowGuestPause = true;
        guestKeyPauseIntents.clear();
        guestScreenPauseIntents.clear();
        guestScreenReasons.clear();
        guestScreenTargets.clear();
        guestScreenPlaces.clear();
        appliedGuestSeqs.clear();
        eitherInCombat = false;
        liveWorldInCombat = false;
        reconnectHold = false;
        effectiveFastForward = false;
        observedFastForward = false;
        pendingGuestFfKeyPress = false;
        guestScreenLevel = false;
        guestScreenIntentUnsent = true;
        guestScreenIntentSentAtMillis = 0L;
        guestScreenIntentSentLevel = false;
        pendingGuestKeyPress = false;
        localSeqCounter = 0L;
        observedPaused = false;
    }

    private static String normalizeSender(String senderId) {
        return (senderId == null || senderId.isBlank()) ? DEFAULT_GUEST_KEY : senderId;
    }
}
