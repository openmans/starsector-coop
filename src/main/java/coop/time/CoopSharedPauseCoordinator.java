package coop.time;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Shared pause and fast-forward coordinator (Phases 11, 25, 27).
 *
 * <p><b>Authority model.</b> The host is authoritative. It tracks pause intents across the host and
 * every connected guest (Phase 27 multi-guest ready) and computes the effective pause as their OR:
 * <pre>effectivePaused = hostPauseIntent || (allowGuestPause &amp;&amp; anyGuestKeyPause)
 *                       || anyGuestScreenPause || anyClusterPause || reconnectHold</pre>
 * The host applies {@code effectivePaused} to its {@code Sector} clock and {@code effectiveFastForward}
 * to {@code CampaignState.fastForward}; both ride {@code TIME_SNAPSHOT} to every guest.
 *
 * <p><b>R13: pause by cluster.</b> A screen is no longer a pause anywhere in the coop mod, so the
 * screen term above now only ever carries the bridge's explicit lever. The pause a player actually
 * asks for is a {@link #applyClusterPauseIntent cluster intent}: stamped with the cluster the presser
 * sits in, applied only while this client shares that cluster, and released with
 * {@link #releaseFromCluster} the moment its owner drops out of it. A cluster intent whose
 * {@code clusterKey} is null keeps the pre-R13 screen-intent behaviour, which is what an older peer's
 * frame and the existing bridge path still use.
 *
 * <p><b>What a cluster is.</b> The coordinator treats the key as opaque - it only ever compares it.
 * The default scope the caller is meant to give it is the <em>engagement</em>, not the star system:
 * two players trading in the same system do not share a freeze, and the player who jumped in from
 * next door does not inherit one. Deriving the key from engine state (the battle, the docked market,
 * the cell the fleet occupies) is the wiring's job, in the pump, where the sector is readable.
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

    // ---- R13: pause by cluster ----
    /**
     * The cluster this client currently sits in (the connected component of campaign cells), or null
     * when clustering is not in use. Set by the caller that knows the map topology; a null value
     * means "no isolation", in which case every cluster intent is accepted and holds the pause.
     */
    private String localClusterKey;
    /** Per-sender explicit cluster pause intents, and the cluster each one was cast in. */
    private final Map<String, Boolean> clusterPauseIntents = new HashMap<>();
    private final Map<String, String> clusterPauseOrigins = new HashMap<>();
    /**
     * Senders whose cluster intent came from an <b>explicit press</b>, not from the once-a-second
     * screen heartbeat. The heartbeat is a level that means "no screen", so it must never clear a
     * press from the same sender - that was the first live-test bug of R13 (a guest's pause vanished
     * within a second of being applied).
     */
    private final Set<String> clusterExplicitSenders = new HashSet<>();
    /** Who this coordinator speaks for, when that is known; only used to find "my own" latch. */
    private String localPlayerId;
    /**
     * This client's own cluster pause, mirrored from the wire: true while the player that owns this
     * coordinator has asked its cluster to stop. Cleared by {@link #releaseFromCluster} when that
     * player drops out, so a pause whose owner has left is never held by its own ghost.
     */
    private boolean localClusterPauseLatch;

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

    /**
     * R13 parity (live test): the host's own press is a <b>cluster</b> press, not a world-wide one.
     * A host sitting in hyperspace must not freeze a guest who is in a system, and vice versa.
     * {@code null} means "no scoping" (pre-R13 callers and tests).
     */
    private String hostPauseCluster;

    public synchronized void setHostPauseIntent(boolean paused, String clusterKey) {
        hostPauseIntent = paused;
        hostPauseCluster = paused ? clusterKey : null;
    }

    /** Whether the host's own press belongs to the cluster this client is in right now. */
    private boolean hostPauseHoldsHere() {
        if (!hostPauseIntent) {
            return false;
        }
        if (hostPauseCluster == null || localClusterKey == null) {
            return true;
        }
        return hostPauseCluster.equals(localClusterKey);
    }

    public synchronized void setHostPauseIntent(boolean paused) {
        // Delegates so an unscoped press cannot inherit the cluster of a previous one: a stale stamp
        // would freeze exactly the player this scoping exists to leave alone.
        setHostPauseIntent(paused, null);
    }

    /**
     * Host pressed the pause key. Resolved against the observed pause state:
     * running &rarr; assert host pause; paused &rarr; clear host pause and all guests' manual key
     * pauses (never clears screen pauses, combat, or reconnect hold).
     */
    public synchronized void onHostPauseKey() {
        if (observedPaused) {
            // R13: a release is a release - it lifts the guest's hold too, not only the host's.
            forceReleaseAllPauses();
        } else {
            hostPauseIntent = true;
            // Stamped with the cluster the host was in when he pressed, so a press in hyperspace
            // does not freeze a guest who is in a system (R13 parity).
            hostPauseCluster = localClusterKey;
        }
    }

    public synchronized boolean hostPauseIntent() {
        return hostPauseIntent;
    }

    /** The cluster the host's own press belongs to, or null when it was not scoped. */
    public synchronized String hostPauseClusterKey() {
        return hostPauseCluster;
    }

    /**
     * R13 live test: "паузу должен снять любой, принудительно".
     *
     * <p>Clears every pause this coordinator holds: the host's own intent, every guest's manual and
     * screen intent, every cluster intent and its latch. Seq watermarks are kept on purpose, so a
     * frame already in flight from before the release cannot resurrect what was just dropped.
     *
     * <p>Called when a player presses pause while the world is already paused - a release wins over
     * any hold, including one owned by the other side.
     */
    public synchronized void forceReleaseAllPauses() {
        hostPauseIntent = false;
        hostPauseCluster = null;
        guestKeyPauseIntents.clear();
        guestScreenPauseIntents.clear();
        guestScreenReasons.clear();
        guestScreenTargets.clear();
        guestScreenPlaces.clear();
        clusterPauseIntents.clear();
        clusterPauseOrigins.clear();
        clusterExplicitSenders.clear();
        localClusterPauseLatch = false;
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
        clusterPauseIntents.remove(key);
        clusterPauseOrigins.remove(key);
        clusterExplicitSenders.remove(key);
        appliedGuestSeqs.remove(key);
    }

    public synchronized boolean guestKeyPauseIntent() {
        return !guestKeyPauseIntents.isEmpty();
    }

    public synchronized boolean guestScreenPauseIntent() {
        return !guestScreenPauseIntents.isEmpty();
    }

    /* ===================== R13: pause by cluster ===================== */

    /** Who this coordinator speaks for, so {@link #releaseFromCluster} can find its own latch. */
    public synchronized void setLocalPlayerId(String playerId) {
        localPlayerId = (playerId == null || playerId.isBlank()) ? null : playerId.trim();
    }

    public synchronized String localPlayerId() {
        return localPlayerId == null ? "" : localPlayerId;
    }

    /**
     * Declares which cluster this client is in, or null when clustering is not in use.
     *
     * <p>The key is opaque here, and the intended default scope is the engagement the player is in
     * (a battle, a docked market, the cell the fleet occupies) rather than the whole star system: a
     * partner three systems away - or docked while the other one fights - is not in the same cluster
     * and must not be frozen by a press that is not about them.
     *
     * <p>Because the cluster can change without a session ending - a jump out of the cell, a disconnect
     * that leaves the player behind - this deliberately drops the intents that were cast somewhere
     * else. An intent stamped with a cluster we are no longer part of cannot hold our world, and
     * keeping it would be the "the world froze and there is no way out" state in its purest form:
     * the pause's owner is somebody we can no longer even see. Our own latch goes with them, so the
     * next explicit press asserts a fresh intent instead of quietly holding one from a cluster we left.
     */
    public synchronized void setLocalClusterKey(String clusterKey) {
        String normalized = (clusterKey == null || clusterKey.isBlank()) ? null : clusterKey.trim();
        if (java.util.Objects.equals(localClusterKey, normalized)) {
            return;
        }
        localClusterKey = normalized;
        if (normalized == null) {
            // Clustering turned off: every stamped intent is now somebody's, and none has a cluster
            // we can prove we do not share - so they all stay, exactly as a single cluster would.
            return;
        }
        clusterPauseIntents.keySet().removeIf(sender -> !normalized.equals(clusterPauseOrigins.get(sender)));
        clusterPauseOrigins.values().removeIf(origin -> !normalized.equals(origin));
        clusterExplicitSenders.removeIf(sender -> !clusterPauseIntents.containsKey(sender));
        localClusterPauseLatch = false;
    }

    /** The cluster this client is in, or {@code ""} when clustering is not in use. */
    public synchronized String localClusterKey() {
        return localClusterKey == null ? "" : localClusterKey;
    }

    /**
     * This client's own explicit pause request, mirrored locally so the press survives the frames
     * between the send and the host's snapshot.
     */
    public synchronized void setLocalClusterPauseLatch(boolean paused) {
        localClusterPauseLatch = paused;
    }

    public synchronized boolean localClusterPauseLatch() {
        return localClusterPauseLatch;
    }

    /**
     * Records a player's explicit cluster pause, stamped with the cluster it was cast in.
     *
     * <p><b>Only our own cluster's news.</b> An intent whose {@code clusterKey} differs from
     * {@link #localClusterKey()} is refused outright - not stored, not later filtered - because the
     * whole point of the cluster is that a press on the other side of a gate is not a press here.
     *
     * <p><b>Compatibility.</b> {@code clusterKey == null} is an R12 frame or the bridge path that has
     * no cluster to name: it keeps the pre-R13 behaviour exactly, i.e. it is recorded as a screen
     * intent (see {@link #applyGuestScreenPauseIntent}), which is what the host's
     * {@code PAUSE_INTENT(SCREEN)} handler has always done with it.
     *
     * @return true when the intent was recorded (or, for a null cluster key, whether the screen intent
     *         was by seq); false when it was stale or belonged to another cluster
     */
    public synchronized boolean applyClusterPauseIntent(String senderId, boolean paused, long seq,
                                                        String clusterKey) {
        return applyClusterPauseIntent(senderId, paused, seq, clusterKey, false);
    }

    /**
     * The same intent, saying <b>where the pause came from</b>.
     *
     * <p>{@code explicit == true} is a press: it creates an intent that only another press can
     * clear. {@code false} is the once-a-second screen heartbeat, a level that means "no screen right
     * now" - it may clear an intent of its own kind, and must never clear a press, or the guest's
     * pause disappears about a second after it was applied (the first live bug of R13).
     */
    public synchronized boolean applyClusterPauseIntent(String senderId, boolean paused, long seq,
                                                        String clusterKey, boolean explicit) {
        if (clusterKey == null || clusterKey.trim().isEmpty()) {
            return applyGuestScreenPauseIntent(senderId, paused, seq);
        }
        String origin = clusterKey.trim();
        if (localClusterKey != null && !localClusterKey.equals(origin)) {
            return false;
        }
        String key = normalizeSender(senderId);
        if (seq <= appliedGuestSeqs.getOrDefault(key, Long.MIN_VALUE)) {
            return false;
        }
        appliedGuestSeqs.put(key, seq);
        if (paused) {
            clusterPauseIntents.put(key, Boolean.TRUE);
            clusterPauseOrigins.put(key, origin);
            if (explicit) {
                clusterExplicitSenders.add(key);
            }
        } else if (explicit || !clusterExplicitSenders.contains(key)) {
            clusterPauseIntents.remove(key);
            clusterPauseOrigins.remove(key);
            clusterExplicitSenders.remove(key);
        }
        return true;
    }

    /**
     * Compatibility overload for a frame that names no cluster: identical to the pre-R13 screen
     * intent, which is what an older peer's {@code PAUSE_INTENT} carries.
     */
    public synchronized boolean applyClusterPauseIntent(String senderId, boolean paused, long seq) {
        return applyClusterPauseIntent(senderId, paused, seq, null);
    }

    /**
     * Whether the pause cast in {@code clusterKey} is holding: the OR of the intents stamped with it.
     *
     * <p>{@code clusterKey == null} answers for the pre-R13 world, where the only stamped intent was a
     * screen, so it reports the screen term. Two different clusters never see each other's answer.
     */
    public synchronized boolean pausedForCluster(String clusterKey) {
        if (clusterKey == null || clusterKey.isBlank()) {
            return !guestScreenPauseIntents.isEmpty();
        }
        String origin = clusterKey.trim();
        for (String sender : clusterPauseIntents.keySet()) {
            if (origin.equals(clusterPauseOrigins.get(sender))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether any accepted cluster intent is holding the pause.
     *
     * <p>Equivalent to "the pause in <em>our</em> cluster", because an intent cast anywhere else is
     * never stored (see {@link #applyClusterPauseIntent}), and {@link #setLocalClusterKey} drops the
     * ones left behind when the cluster changes.
     */
    public synchronized boolean clusterPauseHeld() {
        return !clusterPauseIntents.isEmpty();
    }

    /** The sender whose cluster intent is holding the pause, or {@code ""} when none is. */
    public synchronized String clusterPauseSenderId() {
        for (String key : clusterPauseIntents.keySet()) {
            if (key != null && !key.isEmpty()) {
                return key;
            }
        }
        return "";
    }

    /** The cluster the held intent was cast in, or {@code ""} when none is held. */
    public synchronized String clusterPauseOrigin() {
        for (String origin : clusterPauseOrigins.values()) {
            if (origin != null && !origin.isEmpty()) {
                return origin;
            }
        }
        return "";
    }

    /**
     * A copy of {@code sender -> cluster} for every held cluster intent, so a caller that tracks
     * several guests can ask which of them has left its cluster without touching this state.
     */
    public synchronized Map<String, String> clusterPauseOrigins() {
        return new HashMap<>(clusterPauseOrigins);
    }

    /**
     * A player dropped out of its cluster: drop the pause it cast there and its local latch.
     *
     * <p>This is the anti-deadlock half of R13. A pause is a claim on the world, and a claim whose
     * owner is no longer in the cluster is a world nobody can unfreeze - the player cannot press
     * anything any more, and the surviving player has no control that names the departed one. The
     * seq watermark is deliberately kept, so a frame already in flight from before the departure
     * cannot resurrect what was just released; a rejoin resets the watermark through
     * {@link #resetGuestIntentWatermark(String)} as it always has.
     *
     * @return true when something was actually released
     */
    public synchronized boolean releaseFromCluster(String playerId) {
        String key = normalizeSender(playerId);
        boolean hadIntent = clusterPauseIntents.remove(key) != null;
        clusterPauseOrigins.remove(key);
        clusterExplicitSenders.remove(key);
        // A mixed-version peer may still be holding the old screen term; releasing the player must
        // release that too, or the departure fixes nothing on a link that still speaks R12.
        boolean hadScreen = guestScreenPauseIntents.containsKey(key);
        if (hadScreen) {
            forceClearGuestScreenPauseIntent(key);
        }
        boolean latch = false;
        if (localPlayerId != null && normalizeSender(localPlayerId).equals(key)) {
            latch = localClusterPauseLatch;
            localClusterPauseLatch = false;
        }
        return hadIntent || hadScreen || latch;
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
     * Host override: drop every cluster intent, keeping the seq watermarks so an in-flight frame
     * cannot resurrect what was just released.
     *
     * <p>The counterpart of {@link #forceClearGuestScreenPauseIntent} for the R13 intents, and the
     * reason a pause cannot survive its owner: {@code releasePartnerPause} and the abandoned-guest
     * TTL both release through here, so no path can clear the screen term and leave a cluster term
     * holding the world.
     */
    public synchronized void forceClearClusterPauseIntents() {
        clusterPauseIntents.clear();
        clusterPauseOrigins.clear();
        clusterExplicitSenders.clear();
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

    /**
     * Combat is tracked, but it is <b>not</b> a pause in R13.
     *
     * <p>{@code coop.liveWorldInCombat} used to choose between "the world stops while anybody
     * fights" and "the world runs"; R13 makes the second the only behaviour, because a pause is now
     * something a player asks for and a fight is not an ask. The setter and the option are kept so
     * the option file, the options page and every caller keep working, but the flag no longer
     * decides {@link #effectivePaused()} - see {@link #liveWorldInCombat()} for the ignored value.
     */
    public synchronized void setLiveWorldInCombat(boolean live) {
        liveWorldInCombat = live;
    }

    /**
     * The value {@code coop.liveWorldInCombat} last had. <b>Ignored for the pause:</b> combat never
     * pauses the world in R13 whatever this says, so it exists only so the option can still be
     * stored, shown and read back.
     */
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

    /**
     * The host-authoritative effective pause: the OR of all active intents.
     *
     * <p><b>R13: combat is not one of them.</b> There is deliberately no {@code eitherInCombat} term
     * any more - the world keeps ticking while a player fights, at 1x, whatever
     * {@code coop.liveWorldInCombat} says. A pause has to be asked for: the host's key, a guest's key
     * intent (when {@code allowGuestPause} allows it), a pre-R13 screen intent, an R13 cluster intent
     * or the reconnect hold.
     */
    public synchronized boolean effectivePaused() {
        return hostPauseHoldsHere()
                || (allowGuestPause && !guestKeyPauseIntents.isEmpty())
                || !guestScreenPauseIntents.isEmpty()
                || !clusterPauseIntents.isEmpty()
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
        clusterPauseIntents.clear();
        clusterPauseOrigins.clear();
        localClusterKey = null;
        localPlayerId = null;
        localClusterPauseLatch = false;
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
