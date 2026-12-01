package coop.combat.live;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatUIAPI;
import com.fs.starfarer.api.combat.ShieldAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import coop.combat.live.CoopCombatNetCodec.PilotInput;
import coop.util.CoopLog;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

import java.util.List;

/**
 * Captures real-time local piloting inputs on the joining partner's combat client (LWJGL keyboard,
 * mouse buttons, world-space mouse aim via {@link ViewportAPI}, weapon group selection, autofire
 * toggles, ship-switch key {@code X} — with {@code F8}/{@code ]}/{@code [} kept as aliases —,
 * synchronized combat pause {@code Space}, and the vanilla Shift follow-the-cursor modifier).
 *
 * <p><b>{@code X} is the ship-switch key, and that was the 0.4.3 report.</b> The player said "the
 * default button is X" and nothing happened: {@code X} was captured as a second decelerate key, so
 * the press only slowed the hull while the authority never heard a switch request. {@code S} keeps
 * decelerate; {@code X} now means "next own hull", and the aliases keep the old habit working.
 * {@link CoopShipSwitchKey} owns the mapping.
 *
 * <p><b>A switch press must not depend on one input path.</b> The press is taken from three places,
 * in order: the pre-core hook ({@code processInputPreCoreControls}, the pass that provably sees the
 * frame's real events — that is how the RMB shield claim works), the frame's event list, and the
 * LWJGL polling edge. The first one wins, the latches are kept current either way, so one physical
 * press is one request no matter which path noticed it.
 *
 * <p><b>The right mouse button is claimed twice, and that was the 0.4.2 shield report.</b> The
 * player's hull in a puppet arena is the engine's player ship, so vanilla's {@code CombatState}
 * turns RMB into {@code TOGGLE_SHIELD_OR_PHASE_CLOAK} for it — and the capture then read the same
 * press and flipped <em>its own</em> {@code desiredShieldOn} on top of the state vanilla had just
 * changed. Two inversions from one press: the packet said "down" whenever the player asked for
 * "up", and the authority never raised anything. {@link #preCoreInput} removes the overlap: it runs
 * before vanilla's core controls (the engine calls it from the combat map, ahead of
 * {@code controlPlayerShip}) and takes the RMB press for the shielded pilot hull, so exactly one
 * side decides what the shield does. The shield toggle is also on
 * {@link CoopPilotCockpit#localBlockedCommands()} as a backstop for any path that queues it anyway.
 *
 * <p>The player's click is answered locally at once ({@link #applyToPuppet}) and reconciled with the
 * authority's stream by {@link CoopShieldIntent}: the click wins for a round trip, then the
 * authority's state is adopted — it never leaves the client demanding a shield the engine refused.
 */
public final class CoopCombatInputCapture {

    public record CaptureResult(PilotInput input, int shipSwitchDelta, boolean pauseTogglePressed) {
    }

    /** One line a second at most: a click is a player action, not a frame event. */
    private static final long SHIELD_CLICK_LOG_INTERVAL_MILLIS = 1_000L;
    /** Same throttle for the switch key: a held key is not a stream of requests. */
    private static final long SWITCH_PRESS_LOG_INTERVAL_MILLIS = 1_000L;

    private int inputSeq;
    private int selectedGroup;
    private int autofireMask;
    private boolean autofireInitialized;
    /** The pilot's shield intent, arbitrated against the authority's stream. */
    private final CoopShieldIntent shieldIntent = new CoopShieldIntent();
    /** Set by {@link #preCoreInput} when it took an RMB press away from vanilla this frame. */
    private boolean rmbClickFromPreCore;
    private long lastShieldClickLogAtMillis;
    private long lastSwitchPressLogAtMillis;
    /** A switch press the pre-core pass saw; consumed by the next {@link #capture}. */
    private int queuedSwitchDelta;
    private int queuedSwitchKey;
    /** Which switch key the polled edges just fired on, for the one log line. */
    private int polledSwitchKey;
    private boolean prevRmbDown;
    private boolean prevXDown;
    private boolean prevF8Down;
    private boolean prevBracketNextDown;
    private boolean prevBracketPrevDown;
    private boolean prevSpaceDown;

    public void reset() {
        inputSeq = 0;
        selectedGroup = 0;
        autofireMask = 0;
        autofireInitialized = false;
        shieldIntent.reset(false);
        rmbClickFromPreCore = false;
        lastShieldClickLogAtMillis = 0L;
        lastSwitchPressLogAtMillis = 0L;
        queuedSwitchDelta = 0;
        queuedSwitchKey = 0;
        polledSwitchKey = 0;
        prevRmbDown = false;
        prevXDown = false;
        prevF8Down = false;
        prevBracketNextDown = false;
        prevBracketPrevDown = false;
        prevSpaceDown = false;
    }

    public void resetForShipSwitch(ShipAPI newShip) {
        selectedGroup = 0;
        autofireInitialized = false;
        shieldIntent.reset(false);
        rmbClickFromPreCore = false;
        lastShieldClickLogAtMillis = 0L;
        syncDefaultsFromShip(newShip);
    }

    private void syncDefaultsFromShip(ShipAPI ship) {
        if (ship == null || autofireInitialized) {
            return;
        }
        autofireInitialized = true;
        int mask = 0;
        List<WeaponGroupAPI> groups = ship.getWeaponGroupsCopy();
        if (groups != null) {
            for (int i = 0; i < Math.min(groups.size(), 7); i++) {
                WeaponGroupAPI g = groups.get(i);
                if (g != null && g.isAutofiring()) {
                    mask |= (1 << i);
                }
            }
        }
        autofireMask = mask;
        ShieldAPI sh = ship.getShield();
        if (sh != null && sh.getType() != ShieldAPI.ShieldType.NONE) {
            shieldIntent.reset(sh.isOn());
        }
    }

    /**
     * Whether this hull's RMB belongs to the co-op cockpit instead of vanilla's core controls: a
     * live, shielded hull the player actually flies, outside the command UI (where the mouse is a
     * cursor). A phase hull is deliberately excluded — vanilla's own toggle plus the streamed phase
     * state already work, and its control is a hold rather than a toggle.
     */
    static boolean claimsShieldKey(boolean hasShield, boolean alive, boolean hulk, boolean inCommandUi) {
        return hasShield && alive && !hulk && !inCommandUi;
    }

    /**
     * Runs before vanilla's core controls (the engine's combat map calls every plugin's
     * {@code processInputPreCoreControls} ahead of {@code CombatState.controlPlayerShip}) and
     * consumes the RMB press that means "shield" here. It is also where the switch key is read: this
     * pass sees the frame's real key events before Starsector's own controls can act on (and consume)
     * them, which is why the observer camera and the pilot's ship switch both take their press from
     * here first.
     *
     * <p>Without the shield half vanilla toggles the puppet's shield on the same press the capture
     * reads, and the two flips cancel: the authority is told "down" exactly when the player asked for
     * "up".
     *
     * @return true when an RMB press was taken (so the caller can log the claim once)
     */
    public boolean preCoreInput(ShipAPI pilotedShip, List<InputEventAPI> events, boolean inCommandUi) {
        if (events == null || events.isEmpty()) {
            return false;
        }
        // Switch keys first, and for every mode: a pilot asks the authority for another hull, an
        // observer steps its camera. This pass is the one place the frame's real key events are
        // guaranteed to be seen before Starsector acts on them, so it is the primary source.
        noteSwitchKeyPresses(events);
        if (pilotedShip == null) {
            return false;
        }
        ShieldAPI shield = null;
        boolean alive = false;
        boolean hulk = true;
        try {
            shield = pilotedShip.getShield();
            alive = pilotedShip.isAlive();
            hulk = pilotedShip.isHulk();
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
        boolean hasShield = shield != null && shield.getType() != ShieldAPI.ShieldType.NONE;
        if (!claimsShieldKey(hasShield, alive, hulk, inCommandUi)) {
            return false;
        }
        boolean claimed = false;
        for (InputEventAPI ev : events) {
            if (ev == null || ev.isConsumed() || !ev.isRMBDownEvent()) {
                continue;
            }
            ev.consume();
            rmbClickFromPreCore = true;
            claimed = true;
        }
        return claimed;
    }

    public CaptureResult capture(CombatEngineAPI engine, String battleId,
                                 ShipAPI pilotedShip, int shipNetId,
                                 List<InputEventAPI> events, long nowMillis) {
        syncDefaultsFromShip(pilotedShip);

        CombatUIAPI ui = engine == null ? null : engine.getCombatUI();
        boolean inCommandUi = ui != null && (ui.isShowingCommandUI() || ui.isShowingDeploymentDialog());

        int switchDelta = 0;
        int switchKey = 0;
        String switchSource = "";
        boolean pausePressed = false;
        boolean rmbClicked = false;

        // One physical press, one request: the pre-core pass wins, then the frame's events, then the
        // polling edge. Every path updates its own latch, so the same press cannot be counted twice.
        int queuedSwitch = takeSwitchKeyPress();
        if (queuedSwitch != 0) {
            switchDelta = queuedSwitch;
            switchKey = queuedSwitchKey;
            switchSource = "pre-core pass";
        }

        if (events != null) {
            for (InputEventAPI ev : events) {
                if (ev == null || ev.isConsumed()) {
                    continue;
                }
                if (ev.isKeyDownEvent()) {
                    int key = ev.getEventValue();
                    int switchForKey = CoopShipSwitchKey.deltaForKey(key);
                    if (switchForKey != 0) {
                        if (switchDelta == 0) {
                            switchDelta = switchForKey;
                            switchKey = key;
                            switchSource = "key event";
                        }
                    } else if (key == Keyboard.KEY_SPACE) {
                        pausePressed = true;
                    } else if (!inCommandUi) {
                        int grp = numberKeyToGroup(key);
                        if (grp >= 0) {
                            boolean ctrl = Keyboard.isKeyDown(Keyboard.KEY_LCONTROL)
                                    || Keyboard.isKeyDown(Keyboard.KEY_RCONTROL);
                            if (ctrl) {
                                autofireMask ^= (1 << grp);
                            } else {
                                selectedGroup = grp;
                            }
                        }
                    }
                } else if (ev.isRMBDownEvent() && !inCommandUi) {
                    rmbClicked = true;
                }
            }
        }

        // Edge fallbacks via LWJGL polling in case Starsector consumed the event before our plugin
        boolean rmbNow = !inCommandUi && safeMouseDown(1);
        boolean rmbEdge = rmbNow && !prevRmbDown;
        prevRmbDown = rmbNow;

        // Latches are always kept current, even when another path already took this press, so the
        // edge fires once. X is first because it is the default key the player reaches for.
        int polledSwitch = pollSwitchKeys();
        if (polledSwitch != 0 && switchDelta == 0) {
            switchDelta = polledSwitch;
            switchKey = polledSwitchKey;
            switchSource = "held key";
        }

        boolean spaceNow = safeKeyDown(Keyboard.KEY_SPACE);
        if (spaceNow && !prevSpaceDown) {
            pausePressed = true;
        }
        prevSpaceDown = spaceNow;

        // One press, one intent. The pre-core pass already claimed the event (it is consumed by the
        // time we look), so its flag and the raw edge must not both flip the shield.
        boolean shieldClick = rmbClicked || rmbClickFromPreCore;
        if (rmbEdge && !shieldClick) {
            shieldClick = true;
        }
        rmbClickFromPreCore = false;

        int mask = 0;
        if (!inCommandUi && pilotedShip != null && pilotedShip.isAlive() && !pilotedShip.isHulk()) {
            boolean shiftHeld = safeKeyDown(Keyboard.KEY_LSHIFT) || safeKeyDown(Keyboard.KEY_RSHIFT);
            boolean strafeHeld = shiftHeld || (ui != null && ui.isStrafeToggledOn());
            // Starsector's Shift is "follow the cursor": the authority turns the hull toward the
            // mouse target and accelerates once it is roughly pointed there.
            if (shiftHeld) {
                mask |= CoopCombatNetCodec.CMD_FOLLOW_CURSOR;
            }

            if (safeKeyDown(Keyboard.KEY_W) || safeKeyDown(Keyboard.KEY_UP)) {
                mask |= CoopCombatNetCodec.CMD_ACCEL;
            }
            if (safeKeyDown(Keyboard.KEY_S) || safeKeyDown(Keyboard.KEY_DOWN)) {
                mask |= CoopCombatNetCodec.CMD_BACK;
            }
            // X is NOT decelerate any more: it is the ship-switch key (see CoopShipSwitchKey), and
            // binding it twice meant the player's switch press only ever braked his hull.
            if (safeKeyDown(Keyboard.KEY_A) || safeKeyDown(Keyboard.KEY_LEFT)) {
                mask |= strafeHeld ? CoopCombatNetCodec.CMD_STRAFE_LEFT : CoopCombatNetCodec.CMD_TURN_LEFT;
            }
            if (safeKeyDown(Keyboard.KEY_D) || safeKeyDown(Keyboard.KEY_RIGHT)) {
                mask |= strafeHeld ? CoopCombatNetCodec.CMD_STRAFE_RIGHT : CoopCombatNetCodec.CMD_TURN_RIGHT;
            }
            if (safeKeyDown(Keyboard.KEY_Q)) {
                mask |= CoopCombatNetCodec.CMD_STRAFE_LEFT;
            }
            if (safeKeyDown(Keyboard.KEY_E)) {
                mask |= CoopCombatNetCodec.CMD_STRAFE_RIGHT;
            }
            if (safeMouseDown(0)) {
                mask |= CoopCombatNetCodec.CMD_FIRE | CoopCombatNetCodec.CMD_USE_SELECTED;
            }
            if (safeKeyDown(Keyboard.KEY_F)) {
                mask |= CoopCombatNetCodec.CMD_USE_SYSTEM;
            }
            if (safeKeyDown(Keyboard.KEY_V)) {
                mask |= CoopCombatNetCodec.CMD_VENT;
            }
            if (safeKeyDown(Keyboard.KEY_Z)) {
                mask |= CoopCombatNetCodec.CMD_PULL_FIGHTERS;
            }

            // Shield / Phase Cloak handling
            boolean isPhaseShip = pilotedShip.getPhaseCloak() != null
                    && (pilotedShip.getShield() == null
                    || pilotedShip.getShield().getType() == ShieldAPI.ShieldType.NONE);
            if (isPhaseShip) {
                // Vanilla phases while RMB is held, and the streamed phase state is the visual.
                shieldIntent.setDesired(rmbNow);
                mask |= CoopCombatNetCodec.CMD_SHIELD_HAS_DESIRED;
                if (shieldIntent.desired()) {
                    mask |= CoopCombatNetCodec.CMD_SHIELD_DESIRED_ON;
                }
            } else {
                // Shield stays on the right mouse button, exactly as in vanilla. Shift is NOT the
                // shield: in Starsector it is "follow the cursor", and it is captured as its own
                // command bit above.
                if (shieldClick) {
                    boolean nowOn = shieldIntent.click(nowMillis);
                    applyToPuppet(pilotedShip, nowOn);
                    logShieldClick(pilotedShip, shipNetId, nowOn, nowMillis);
                }
                mask |= CoopCombatNetCodec.CMD_SHIELD_HAS_DESIRED;
                if (shieldIntent.desired()) {
                    mask |= CoopCombatNetCodec.CMD_SHIELD_DESIRED_ON;
                }
            }
        }

        // Convert mouse screen coordinates to world coordinates via ViewportAPI
        float worldX = pilotedShip != null ? pilotedShip.getLocation().x : 0f;
        float worldY = pilotedShip != null ? pilotedShip.getLocation().y : 0f;
        if (engine != null && engine.getViewport() != null) {
            try {
                ViewportAPI vp = engine.getViewport();
                worldX = vp.convertScreenXToWorldX(Mouse.getX());
                worldY = vp.convertScreenYToWorldY(Mouse.getY());
            } catch (Throwable ignored) {
            }
        }

        if (switchDelta != 0) {
            // One line per press: the next live report has to say whether the key reached the mod at
            // all, before anyone blames the authority.
            logSwitchPress(switchKey, switchDelta, shipNetId, switchSource, nowMillis);
        }

        inputSeq++;
        PilotInput input = new PilotInput(battleId, inputSeq, shipNetId, mask,
                worldX, worldY, selectedGroup, autofireMask);
        return new CaptureResult(input, switchDelta, pausePressed);
    }

    /**
     * One line a second per press: which key asked, which way, and from which pass it was read.
     * The 0.4.3 report ("I press X and nothing happens") had no log line anywhere on this path, so
     * the only evidence was the absence of a switch on the other side.
     */
    private void logSwitchPress(int key, int delta, int shipNetId, String source, long nowMillis) {
        if (nowMillis - lastSwitchPressLogAtMillis < SWITCH_PRESS_LOG_INTERVAL_MILLIS) {
            return;
        }
        lastSwitchPressLogAtMillis = nowMillis;
        CoopLog.info(CoopCombatInputCapture.class, "Coop pilot switch: ["
                + CoopShipSwitchKey.nameOf(key) + "] asks the authority for the "
                + CoopShipSwitchKey.describe(delta) + " own ship (delta=" + delta
                + ", seat netId=" + shipNetId + ", seen in the " + source + ")");
    }

    /**
     * Queues a switch press the pre-core pass saw. The queue is what makes the key independent of
     * the frame's event list: {@code processInputPreCoreControls} is called with the real events
     * before Starsector's own controls consume them, and that pass also runs for an observer (whose
     * camera steps with the same key).
     */
    private void noteSwitchKeyPresses(List<InputEventAPI> events) {
        for (InputEventAPI ev : events) {
            if (ev == null) {
                continue;
            }
            int key;
            try {
                if (ev.isConsumed() || !ev.isKeyDownEvent()) {
                    continue;
                }
                key = ev.getEventValue();
            } catch (RuntimeException | LinkageError ignored) {
                continue; // an event we cannot read is not a press
            }
            int delta = CoopShipSwitchKey.deltaForKey(key);
            if (delta == 0) {
                continue;
            }
            // A human presses one switch key at a time; the last one this frame is the request.
            queuedSwitchDelta = delta;
            queuedSwitchKey = key;
        }
    }

    /**
     * The press the pre-core pass queued, as ±1, or 0 when there is none. Consuming it here is what
     * keeps one press from also being counted by the event loop and the polling edge.
     *
     * <p>No timestamp is involved on purpose: {@code processInputPreCoreControls} and the frame's
     * {@code advance} belong to the same frame, so the queue holds at most the press of the frame in
     * progress. A press made while the battle is paused waits for the first frame after it, which is
     * what the player asked for.
     */
    public int takeSwitchKeyPress() {
        int delta = queuedSwitchDelta;
        if (delta == 0) {
            return 0;
        }
        queuedSwitchDelta = 0;
        return delta > 0 ? CoopShipSwitchKey.NEXT : CoopShipSwitchKey.PREVIOUS;
    }

    /** The key behind the last press, for the log line that names it. */
    public int lastSwitchKey() {
        return queuedSwitchKey;
    }

    /**
     * Polling edges for all four switch keys, one delta per frame. The latches advance every call
     * whether or not the delta is used, so a press is never counted twice and a held key never
     * repeats.
     */
    private int pollSwitchKeys() {
        int delta = 0;
        boolean x = safeKeyDown(Keyboard.KEY_X);
        if (x && !prevXDown) {
            delta = CoopShipSwitchKey.NEXT;
            polledSwitchKey = Keyboard.KEY_X;
        }
        prevXDown = x;

        boolean f8 = safeKeyDown(Keyboard.KEY_F8);
        if (f8 && !prevF8Down && delta == 0) {
            delta = CoopShipSwitchKey.NEXT;
            polledSwitchKey = Keyboard.KEY_F8;
        }
        prevF8Down = f8;

        boolean next = safeKeyDown(Keyboard.KEY_RBRACKET);
        if (next && !prevBracketNextDown && delta == 0) {
            delta = CoopShipSwitchKey.NEXT;
            polledSwitchKey = Keyboard.KEY_RBRACKET;
        }
        prevBracketNextDown = next;

        boolean previous = safeKeyDown(Keyboard.KEY_LBRACKET);
        if (previous && !prevBracketPrevDown && delta == 0) {
            delta = CoopShipSwitchKey.PREVIOUS;
            polledSwitchKey = Keyboard.KEY_LBRACKET;
        }
        prevBracketPrevDown = previous;
        return delta;
    }

    /**
     * Applies the intent to the local projection at once, so the shield answers the click without
     * waiting for the authority's round trip. Idempotent: only a shield that is on the wrong side of
     * the answer is toggled.
     */
    static void applyToPuppet(ShipAPI ship, boolean on) {
        if (ship == null) {
            return;
        }
        try {
            ShieldAPI shield = ship.getShield();
            if (shield == null || shield.getType() == ShieldAPI.ShieldType.NONE) {
                return;
            }
            if (on && shield.isOff()) {
                shield.toggleOn();
            } else if (!on && shield.isOn()) {
                shield.toggleOff();
            }
        } catch (RuntimeException | LinkageError ignored) {
            // A projection that refuses the write still follows the stream on the next state frame.
        }
    }

    /**
     * One authoritative shield sample for the hull the player flies. The client applies the answer
     * this returns instead of the raw flag, so a state frame that has not heard about the click yet
     * cannot undo it — and a shield the engine refuses is adopted (with one log line) instead of
     * being demanded forever.
     */
    public boolean onAuthoritativeShield(boolean authoritativeOn, long nowMillis, int shipNetId) {
        CoopShieldIntent.Settle settle = shieldIntent.settle(authoritativeOn, nowMillis);
        if (settle == CoopShieldIntent.Settle.GAVE_UP) {
            CoopLog.info(CoopCombatInputCapture.class, "Coop pilot shield: the authority never took"
                    + " the last click for netId=" + shipNetId + "; following its state again ("
                    + (authoritativeOn ? "up" : "down") + ")");
        }
        return shieldIntent.desired();
    }

    /** The intent the pilot currently holds, for the packet and for the HUD. */
    public boolean desiredShieldOn() {
        return shieldIntent.desired();
    }

    /** Whether a click is still waiting for the authority (used to skip the raw stream write). */
    public boolean isShieldIntentPending(long nowMillis) {
        return shieldIntent.isPending(nowMillis);
    }

    /** One throttled line per click: the next live report has to say what the client asked for. */
    private void logShieldClick(ShipAPI ship, int shipNetId, boolean nowOn, long nowMillis) {
        if (nowMillis - lastShieldClickLogAtMillis < SHIELD_CLICK_LOG_INTERVAL_MILLIS) {
            return;
        }
        lastShieldClickLogAtMillis = nowMillis;
        String hull = "?";
        try {
            if (ship.getHullSpec() != null) {
                hull = ship.getHullSpec().getHullId();
            }
        } catch (RuntimeException | LinkageError ignored) {
            // The log line is worth more than the hull id; keep the id at "?".
        }
        CoopLog.info(CoopCombatInputCapture.class, "Coop pilot RMB: shield " + (nowOn ? "ON" : "OFF")
                + " requested for " + hull + " netId=" + shipNetId
                + " (click answers the puppet locally, the authority follows)");
    }

    private static int numberKeyToGroup(int key) {
        return switch (key) {
            case Keyboard.KEY_1 -> 0;
            case Keyboard.KEY_2 -> 1;
            case Keyboard.KEY_3 -> 2;
            case Keyboard.KEY_4 -> 3;
            case Keyboard.KEY_5 -> 4;
            case Keyboard.KEY_6 -> 5;
            case Keyboard.KEY_7 -> 6;
            default -> -1;
        };
    }

    private static boolean safeKeyDown(int key) {
        try {
            return Keyboard.isCreated() && Keyboard.isKeyDown(key);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeMouseDown(int button) {
        try {
            return Mouse.isCreated() && Mouse.isButtonDown(button);
        } catch (Throwable ignored) {
            return false;
        }
    }
}
