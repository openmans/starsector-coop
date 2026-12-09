package coop.combat.live;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatUIAPI;
import com.fs.starfarer.api.combat.ShieldAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import coop.combat.live.CoopCombatNetCodec.PilotInput;
import coop.util.CoopLog;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

import java.util.List;
import java.util.function.ToIntFunction;

/**
 * Captures real-time local piloting inputs on the joining partner's combat client (LWJGL keyboard,
 * mouse buttons, world-space mouse aim via {@link ViewportAPI}, weapon group selection, autofire
 * toggles, ship-switch key {@code X} — with {@code F8}/{@code ]}/{@code [} kept as aliases —,
 * synchronized combat pause {@code Space}, and the vanilla Shift follow-the-cursor modifier).
 *
 * <p><b>Weapon groups are read from the hull, not from the events, and that was the 0.4.4
 * report.</b> The player said "it only ever fires the group that was selected by default, pressing
 * another number changes nothing, and Ctrl+number does nothing either". The piloted hull here
 * <em>is</em> {@code engine.getPlayerShip()}, so vanilla's own {@code CombatState.controlPlayerShip}
 * turns the number keys into {@code SELECT_GROUP} and Ctrl+number into {@code TOGGLE_AUTOFIRE} on
 * that hull and consumes every one of those events. The capture used to take its
 * {@code selectedGroup}/{@code autofireMask} only from <em>unconsumed</em> events, so both stayed at
 * their seat-time values forever and the authority kept firing group 0. The hull's own state is the
 * truth: it already has vanilla's answer for this frame (ships advance before every-frame plugins),
 * so {@link #capture} reads {@code getSelectedGroupAPI()} and the groups' autofire flags. The
 * pre-core pass keeps the raw presses as a backstop for the cases vanilla does not apply them (the
 * battle is paused, the hull's controls are still locked, a key is unbound) — one press is still one
 * change, never two.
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

    /**
     * How a target hull is turned into a net id: the client's own map, injected by
     * {@code CoopLiveCombatClient}. Null means "this capture cannot resolve puppets" (test fixtures,
     * a capture built before the arena exists) and therefore never sends a target.
     */
    private ToIntFunction<ShipAPI> targetNetIdLookup;
    /**
     * The hull under the cursor, from the client's own map. Injected for the same reason, and used
     * only when vanilla refused the press: {@code CoopPilotTarget} then takes the hull the mod can
     * see instead of the one vanilla would not.
     */
    private CursorHullLookup cursorHullLookup;
    /** The hull object the pilot had selected last frame, so the lookup runs only on a change. */
    private ShipAPI lastTargetHull;
    /** The net id of {@link #lastTargetHull}, and whether the map knew that hull at all. */
    private int lastVanillaNetId;
    private boolean lastVanillaKnown;
    /** The net id last put in a packet, and the one last written to the log. */
    private int lastTargetNetId;
    private int loggedTargetNetId;
    /** LWJGL code of vanilla's own {@code SHIP_TARGET_SHIP} action; MIN_VALUE = not read yet. */
    private int targetKeyCode = Integer.MIN_VALUE;
    private boolean prevTargetKeyDown;

    /** One line a second at most: a click is a player action, not a frame event. */
    private static final long SHIELD_CLICK_LOG_INTERVAL_MILLIS = 1_000L;
    /** Same throttle for the switch key: a held key is not a stream of requests. */
    private static final long SWITCH_PRESS_LOG_INTERVAL_MILLIS = 1_000L;
    /**
     * Same idea for the weapon groups: a change is worth a line, a held key is not. The line is
     * delayed, never dropped — the last state always reaches the log within this window.
     */
    private static final long WEAPON_GROUP_LOG_INTERVAL_MILLIS = 250L;

    private int inputSeq;
    private int selectedGroup;
    private int autofireMask;
    private boolean autofireInitialized;
    /** A number key one of the passes saw this frame (0-6), or -1. */
    private int pendingGroupPress = -1;
    /** Ctrl+number presses seen this frame, one bit per group. */
    private int pendingAutofireToggleMask;
    /** The hull's autofire mask at the end of the previous frame (for "did vanilla take this toggle?"). */
    private int lastObservedAutofireMask = -1;
    /** Group count at the previous frame; a change means a re-grouped hull and a new baseline. */
    private int lastGroupCount;
    /** What the last log line said, so a change (and only a change) is reported. */
    private int loggedGroup = -1;
    private int loggedAutofireMask = -1;
    private long lastWeaponGroupLogAtMillis;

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
        lastTargetHull = null;
        lastVanillaNetId = 0;
        lastVanillaKnown = false;
        lastTargetNetId = 0;
        loggedTargetNetId = 0;
        pendingGroupPress = -1;
        pendingAutofireToggleMask = 0;
        lastObservedAutofireMask = -1;
        lastGroupCount = 0;
        loggedGroup = -1;
        loggedAutofireMask = -1;
        lastWeaponGroupLogAtMillis = 0L;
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
        // The vanilla binding is re-read per arena: the player may have rebound the target key
        // between battles, and a cached code would keep listening on the old one.
        targetKeyCode = Integer.MIN_VALUE;
        prevTargetKeyDown = false;
    }

    public void resetForShipSwitch(ShipAPI newShip) {
        selectedGroup = 0;
        autofireInitialized = false;
        // A new hull starts with vanilla's own target, not with the previous hull's.
        lastTargetHull = null;
        lastVanillaNetId = 0;
        lastVanillaKnown = false;
        lastTargetNetId = 0;
        loggedTargetNetId = 0;
        pendingGroupPress = -1;
        pendingAutofireToggleMask = 0;
        lastObservedAutofireMask = -1;
        lastGroupCount = 0;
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
        // Weapon groups are noted here too, but they are a backstop: vanilla applies the same keys
        // to the piloted hull (it is the player ship) and consumes them, so the hull's state — read
        // in capture() — is the primary source. This pass only covers the presses vanilla will not
        // apply: paused battle, locked controls, a key nothing is bound to.
        noteWeaponGroupPresses(events, inCommandUi);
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
                        // A second look at the same press: processInputPreCoreControls already saw
                        // it, and the note is idempotent, so one key-down is still one change even
                        // when both passes see the event.
                        noteWeaponGroupPress(key, ctrlDown(ev));
                    }
                } else if (ev.isRMBDownEvent() && !inCommandUi) {
                    rmbClicked = true;
                }
            }
        }

        // Weapon groups: the hull's own state first (vanilla has already applied this frame's
        // digits to it), then this frame's presses as the backstop for the ones vanilla did not
        // apply. One press, one change — the "did vanilla take it?" test is what keeps a press
        // from being counted twice.
        resolveWeaponGroups(pilotedShip, inCommandUi);
        logWeaponGroupsIfChanged(pilotedShip, shipNetId, nowMillis);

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
                // ONE fire command per frame, not two. The old mask set CMD_FIRE and
                // CMD_USE_SELECTED together and the authority issued both, and vanilla's
                // `Ship.advance` maps BOTH onto `fire(true, mouseTarget, amount)`, whose whole body is
                // `selected.advance(...)` (starfarer_obf.jar, Ship.fire at offset 0). Two commands per
                // frame therefore advance the same weapon group twice with the same dt: every
                // weapon's cooldown falls twice as fast and the pilot's guns fire at ~2x the vanilla
                // rate. CMD_USE_SELECTED stays on the wire as an alias the authority collapses.
                mask |= CoopCombatNetCodec.CMD_FIRE;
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
                // On a hull whose cloak IS its system, F is the very same control, so it joins the
                // intent instead of travelling as USE_SYSTEM: two writers on one cloak meant the
                // level-triggered intent toggled straight back what F had just switched on, and the
                // cloak flashed every retry window (see CoopPhasePresentation.systemIsPhaseCloak).
                boolean cloakIsSystem = false;
                try {
                    ShipSystemAPI cloak = pilotedShip.getPhaseCloak();
                    ShipSystemAPI system = pilotedShip.getSystem();
                    cloakIsSystem = cloak != null && (system == null || cloak == system);
                } catch (RuntimeException | LinkageError ignored) {
                    // A hull that cannot answer keeps F as its own USE_SYSTEM.
                }
                boolean phaseKeyHeld = cloakIsSystem && safeKeyDown(Keyboard.KEY_F);
                shieldIntent.setDesired(rmbNow || phaseKeyHeld);
                if (cloakIsSystem) {
                    mask &= ~CoopCombatNetCodec.CMD_USE_SYSTEM;
                }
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

        int targetNetId = resolveTargetNetId(pilotedShip, shipNetId, inCommandUi, worldX, worldY);

        inputSeq++;
        PilotInput input = new PilotInput(battleId, inputSeq, shipNetId, mask,
                worldX, worldY, selectedGroup, autofireMask, targetNetId);
        return new CaptureResult(input, switchDelta, pausePressed);
    }

    /**
     * The hull a capture turns a target into a net id with. {@code CoopLiveCombatClient} injects its
     * puppet map; without it (fixtures, an arena with no stream yet) the patch simply carries
     * "no target", which an older authority reads exactly as before this feature existed.
     */
    public void setTargetNetIdLookup(ToIntFunction<ShipAPI> lookup) {
        this.targetNetIdLookup = lookup;
    }

    /**
     * The client's own view of the cursor, used when vanilla refuses a hull. Same injection rule as
     * {@link #setTargetNetIdLookup}: without it the capture has no second opinion and sends what
     * vanilla picked.
     */
    public void setCursorHullLookup(CursorHullLookup lookup) {
        this.cursorHullLookup = lookup;
    }

    /** A hull under a world-space point, as the client's own arena knows it. */
    public interface CursorHullLookup {
        ShipAPI hullAt(float worldX, float worldY);
    }

    /**
     * Vanilla's own answer, read off the hull the pilot flies, with the mod's own pick behind it.
     *
     * <p>The target is <b>not</b> captured from an event: {@code SHIP_TARGET_SHIP} is a binding
     * {@code CombatState.processInput} handles itself, consumes, and applies through
     * {@code playerShip.setShipTarget(...)} (see {@link CoopPilotTarget}). The hull's state after
     * vanilla's pass is therefore the press, exactly like the weapon groups above — and reading it
     * is also what keeps the mod out of the shield's way: RMB stays the shield key and never selects
     * a target, because in this build it is a different action entirely.
     *
     * <p><b>Vanilla can refuse a hull the pilot plainly pointed at</b> — that is the 0.5.4 report
     * ("only my own summoned hulls"). The refusal for the whole arena used to be self-inflicted (a
     * zero hull damage-taken multiplier made every puppet {@code !isTargetable()}, see
     * {@code CoopLiveCombatClient}), and it is fixed there. What cannot be fixed there is a hull
     * vanilla will never take for its own reasons (a wreck, a piece, a modded hull reporting itself
     * untargetable): so while the target key is down and vanilla still holds nothing, the hull under
     * the cursor is taken from the client's map and written onto the flown hull here.
     *
     * <p>While the level cannot be observed (the command UI is up, the hull is a wreck, no lookup is
     * wired) the last value is kept instead of clearing the partner's target behind his back.
     */
    private int resolveTargetNetId(ShipAPI pilotedShip, int seatNetId, boolean inCommandUi,
                                   float cursorWorldX, float cursorWorldY) {
        if (targetNetIdLookup == null || pilotedShip == null) {
            return lastTargetNetId;
        }
        boolean observable = !inCommandUi;
        try {
            observable = observable && pilotedShip.isAlive() && !pilotedShip.isHulk();
        } catch (RuntimeException | LinkageError ignored) {
            observable = false;
        }
        if (!observable) {
            return lastTargetNetId;
        }
        ShipAPI target;
        try {
            target = pilotedShip.getShipTarget();
        } catch (RuntimeException | LinkageError ignored) {
            return lastTargetNetId; // a hull that cannot answer keeps what the pilot had before
        }
        // The press is read on its own edge, from the binding the player actually has on vanilla's
        // SHIP_TARGET_SHIP action: the key never reaches this capture as an event (vanilla consumes
        // it), and a hardcoded code would be wrong for anyone who rebound it.
        boolean targetKeyPressed = targetKeyPressedThisFrame();

        if (target != lastTargetHull) {
            lastVanillaNetId = 0;
            lastVanillaKnown = false;
            if (target != null) {
                try {
                    lastVanillaNetId = targetNetIdLookup.applyAsInt(target);
                } catch (RuntimeException | LinkageError ignored) {
                    lastVanillaNetId = 0;
                }
            }
            lastTargetHull = target;
            lastVanillaKnown = lastVanillaNetId > 0;
        }
        CoopPilotTarget.Seen vanillaSeen = target == null ? CoopPilotTarget.Seen.NONE
                : lastVanillaKnown ? CoopPilotTarget.Seen.KNOWN : CoopPilotTarget.Seen.UNKNOWN;

        ShipAPI under = null;
        int underNetId = 0;
        if (targetKeyPressed && cursorHullLookup != null) {
            try {
                under = cursorHullLookup.hullAt(cursorWorldX, cursorWorldY);
            } catch (RuntimeException | LinkageError ignored) {
                under = null; // a map that cannot answer is "nothing under the cursor"
            }
            if (under != null) {
                try {
                    underNetId = targetNetIdLookup.applyAsInt(under);
                } catch (RuntimeException | LinkageError ignored) {
                    underNetId = 0;
                }
            }
        }

        CoopPilotTarget.Choice choice = CoopPilotTarget.choose(vanillaSeen, lastVanillaNetId,
                targetKeyPressed, underNetId, seatNetId, lastTargetNetId);
        if (choice.writeLocalTarget() && under != null) {
            // Vanilla refused the hull: put the selection on the flown hull ourselves, so the
            // reticle shows and the next frame reads it back like any other vanilla selection.
            try {
                pilotedShip.setShipTarget(under);
            } catch (RuntimeException | LinkageError ignored) {
                // A hull that refuses still gets the target on the authority's copy below.
            }
        }
        lastTargetNetId = CoopPilotTarget.normalise(choice.netId(), seatNetId);

        // One line per press or per change — never per frame: a click is a player action, and a
        // target that dies produces exactly one line ("vanilla=none wrote=none").
        if (targetKeyPressed || CoopPilotTarget.isChange(loggedTargetNetId, lastTargetNetId)) {
            loggedTargetNetId = lastTargetNetId;
            CoopLog.info(CoopCombatInputCapture.class, CoopPilotTarget.clientLogLine(seatNetId,
                    underNetId, hullIdOf(pilotedShip), lastVanillaNetId, lastTargetNetId,
                    choice.reason()));
        }
        return lastTargetNetId;
    }

    /**
     * Whether vanilla's target key went down this frame. Polled rather than read from the event
     * list for the same reason the other keys are: vanilla consumes the target press before this
     * plugin's frame pass sees it, and the physical key state is the only trace that survives.
     *
     * <p>{@code getCodeFor} answers the LWJGL code of the action, {@code -1} when nothing is bound,
     * and codes from 2000 up are mouse buttons (the game's own naming table). A player who rebinds
     * the action to a mouse button keeps working.
     */
    private boolean targetKeyPressedThisFrame() {
        int code = targetActionCode();
        boolean down = actionDown(code);
        boolean edge = down && !prevTargetKeyDown;
        prevTargetKeyDown = down;
        return edge;
    }

    /**
     * The code to poll for vanilla's target press.
     *
     * <p>{@code SettingsAPI.getCodeFor(String)} is <b>not</b> an action lookup, whatever its name
     * suggests: the game implements it with {@code title.new.new.o00000(String)}, whose map is filled
     * by reflection over the {@code Keyboard.KEY_*} fields ({@code starfarer_obf.jar}, offset 30 in
     * {@code o00000()}) — it answers -1 for an action id such as {@code SHIP_TARGET_SHIP} and the
     * LWJGL code for a key <em>name</em>. It is still asked first, because it costs nothing and
     * would be right if the API ever grew the action half; the fallback is vanilla's own default
     * bind for {@code SHIP_TARGET_SHIP}, <b>R</b>.
     *
     * <p>A player who rebound the action keeps working through the primary path either way: vanilla
     * writes the target itself and the capture reads {@code getShipTarget()}, which never needed to
     * know the key. Only the mod's own pick (the one that rescues a hull vanilla refuses) rides on
     * this code.
     */
    private int targetActionCode() {
        if (targetKeyCode == Integer.MIN_VALUE) {
            int code = -1;
            try {
                // Global.getSettings() is null in a bare unit-test JVM; -1 means "no fallback key".
                com.fs.starfarer.api.SettingsAPI settings = com.fs.starfarer.api.Global.getSettings();
                if (settings != null) {
                    code = settings.getCodeFor("SHIP_TARGET_SHIP");
                }
            } catch (RuntimeException | LinkageError ignored) {
                code = -1;
            }
            if (code <= 0) {
                code = Keyboard.KEY_R; // vanilla's default bind for SHIP_TARGET_SHIP
            }
            targetKeyCode = code;
        }
        return targetKeyCode;
    }

    /** One action code as "is it down", whether the player bound a key or a mouse button. */
    private static boolean actionDown(int code) {
        if (code < 0) {
            return false;
        }
        if (code >= 2000) {
            return safeMouseDown(code - 2000);
        }
        return safeKeyDown(code);
    }

    /** The hull id for the target log line; a hull that refuses keeps "?". */
    private static String hullIdOf(ShipAPI ship) {
        try {
            return ship.getHullSpec() == null ? "?" : ship.getHullSpec().getHullId();
        } catch (RuntimeException | LinkageError ignored) {
            return "?";
        }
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

    /**
     * Reads this frame's weapon-group state off the piloted hull and merges the presses the
     * pre-core pass saw.
     *
     * <p>The hull is {@code engine.getPlayerShip()} in a puppet arena, so vanilla's
     * {@code controlPlayerShip} has just turned this frame's number keys into {@code SELECT_GROUP}
     * and Ctrl+number into {@code TOGGLE_AUTOFIRE} on it — and consumed the events, which is why
     * reading events alone left the authority on group 0 forever. Ships advance before the
     * every-frame plugin pass, so the state read here already contains vanilla's answer for this
     * frame: adopting it is exactly "what the player just did".
     *
     * <p>A press is applied on top only when the hull did not already move to it (paused battle,
     * locked controls, an unbound key). A Ctrl+number is a toggle, so the test is whether the hull's
     * mask bit changed since the previous frame — if it did, vanilla already made the change and
     * flipping it again would undo it.
     */
    private void resolveWeaponGroups(ShipAPI ship, boolean inCommandUi) {
        List<WeaponGroupAPI> groups = null;
        WeaponGroupAPI selected = null;
        if (!inCommandUi && ship != null) {
            try {
                groups = ship.getWeaponGroupsCopy();
                selected = ship.getSelectedGroupAPI();
            } catch (RuntimeException | LinkageError ignored) {
                groups = null;
                selected = null;
            }
        }
        int count = groups == null ? 0 : groups.size();
        int observedGroup = groupIndexOf(selected, groups);
        int observedMask = groups == null ? -1 : autofireMaskOf(groups);
        int previousMask = lastObservedAutofireMask;
        boolean groupsChanged = count > 0 && lastGroupCount > 0 && count != lastGroupCount;
        lastGroupCount = count;

        if (observedGroup >= 0) {
            selectedGroup = observedGroup;
        }
        if (observedMask >= 0 && !groupsChanged) {
            autofireMask = observedMask;
        }
        // A re-grouped hull (a weapon destroyed mid-battle) has a new baseline: the presses of this
        // frame are dropped rather than compared against a mask that described different groups.
        if (groupsChanged) {
            pendingGroupPress = -1;
            pendingAutofireToggleMask = 0;
        }

        // A number key: an explicit request, so it wins over a stale hull state.
        if (pendingGroupPress >= 0) {
            int grp = pendingGroupPress;
            pendingGroupPress = -1;
            if (count == 0 || grp < count) {
                selectedGroup = grp;
                if (count > 0 && observedGroup != grp) {
                    // The hull did not take it itself (paused, locked, unbound): make it show the
                    // same group the authority is about to fire, so the HUD highlight is truthful.
                    giveSelectGroup(ship, grp);
                }
            }
        }

        // Ctrl+number: one toggle per press, exactly once.
        if (pendingAutofireToggleMask != 0) {
            int toggles = pendingAutofireToggleMask;
            pendingAutofireToggleMask = 0;
            for (int i = 0; i < Math.min(count, 7); i++) {
                int bit = 1 << i;
                if ((toggles & bit) == 0) {
                    continue;
                }
                boolean vanillaTook = observedMask >= 0 && previousMask >= 0
                        && ((observedMask ^ previousMask) & bit) != 0;
                if (vanillaTook) {
                    continue; // already in autofireMask: adopted from the hull above
                }
                autofireMask ^= bit;
                applyAutofireToPuppet(groups.get(i), (autofireMask & bit) != 0);
            }
        }

        lastObservedAutofireMask = observedMask;
    }

    /** The index of the hull's selected group, or -1 when the hull cannot answer. Testable. */
    static int groupIndexOf(WeaponGroupAPI selected, List<WeaponGroupAPI> groups) {
        if (selected == null || groups == null) {
            return -1;
        }
        for (int i = 0; i < Math.min(groups.size(), 7); i++) {
            if (groups.get(i) == selected) {
                return i;
            }
        }
        return -1;
    }

    /** The autofire flags of a hull's weapon groups as a bitmask, 7 bits. Testable. */
    static int autofireMaskOf(List<WeaponGroupAPI> groups) {
        if (groups == null) {
            return -1;
        }
        int mask = 0;
        for (int i = 0; i < Math.min(groups.size(), 7); i++) {
            WeaponGroupAPI g = groups.get(i);
            if (g != null && g.isAutofiring()) {
                mask |= (1 << i);
            }
        }
        return mask;
    }

    private static void giveSelectGroup(ShipAPI ship, int group) {
        if (ship == null) {
            return;
        }
        try {
            ship.giveCommand(com.fs.starfarer.api.combat.ShipCommand.SELECT_GROUP, null, group);
        } catch (RuntimeException | LinkageError ignored) {
            // A hull that refuses the command still gets the right group from the authority.
        }
    }

    private static void applyAutofireToPuppet(WeaponGroupAPI group, boolean on) {
        if (group == null) {
            return;
        }
        try {
            if (on && !group.isAutofiring()) {
                group.toggleOn();
            } else if (!on && group.isAutofiring()) {
                group.toggleOff();
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Same: the authority's copy is the one that fires.
        }
    }

    /**
     * One line per change (throttled, delayed rather than dropped): the next live report has to
     * say what the client actually put in the packet, before anyone blames the authority.
     */
    private void logWeaponGroupsIfChanged(ShipAPI ship, int shipNetId, long nowMillis) {
        if (selectedGroup == loggedGroup && autofireMask == loggedAutofireMask) {
            return;
        }
        if (nowMillis - lastWeaponGroupLogAtMillis < WEAPON_GROUP_LOG_INTERVAL_MILLIS) {
            return; // the change is logged on a later frame; lastLogged is left alone on purpose
        }
        lastWeaponGroupLogAtMillis = nowMillis;
        loggedGroup = selectedGroup;
        loggedAutofireMask = autofireMask;
        int count = 0;
        try {
            List<WeaponGroupAPI> groups = ship == null ? null : ship.getWeaponGroupsCopy();
            count = groups == null ? 0 : groups.size();
        } catch (RuntimeException | LinkageError ignored) {
            count = 0;
        }
        CoopLog.info(CoopCombatInputCapture.class, "Coop pilot weapon groups: seat netId=" + shipNetId
                + " sends group " + selectedGroup + " of " + count
                + ", autofire mask " + describeMask(autofireMask)
                + " (read off the piloted hull after vanilla's own controls; the authority fires"
                + " that group)");
    }

    /** {@code 0b0000011} plus the group numbers, so a log line reads without a decoder ring. */
    static String describeMask(int mask) {
        StringBuilder bits = new StringBuilder("0b");
        StringBuilder on = new StringBuilder();
        for (int i = 6; i >= 0; i--) {
            bits.append((mask & (1 << i)) != 0 ? '1' : '0');
        }
        for (int i = 0; i < 7; i++) {
            if ((mask & (1 << i)) != 0) {
                on.append(on.length() == 0 ? "" : ",").append(i);
            }
        }
        return bits + (on.length() == 0 ? " (none)" : " (" + on + ")");
    }

    /**
     * Notes a number key press. Both passes call this for the same physical press, so it must be
     * idempotent: a plain number sets the pending group, a Ctrl+number sets its bit.
     */
    private void noteWeaponGroupPress(int key, boolean ctrl) {
        int grp = numberKeyToGroup(key);
        if (grp < 0) {
            return;
        }
        if (ctrl) {
            pendingAutofireToggleMask |= (1 << grp);
        } else {
            pendingGroupPress = grp;
        }
    }

    /**
     * The pre-core pass's view of this frame's number keys. It runs before Starsector's core
     * controls, so it sees them unconsumed — but it does not consume them: vanilla applying them to
     * the piloted hull is what keeps the local HUD and the selected group in step.
     */
    private void noteWeaponGroupPresses(List<InputEventAPI> events, boolean inCommandUi) {
        if (inCommandUi) {
            return; // the number keys are fleet orders in the command UI
        }
        for (InputEventAPI ev : events) {
            if (ev == null) {
                continue;
            }
            try {
                if (ev.isConsumed() || !ev.isKeyDownEvent()) {
                    continue;
                }
                noteWeaponGroupPress(ev.getEventValue(), ctrlDown(ev));
            } catch (RuntimeException | LinkageError ignored) {
                // An event we cannot read is not a press.
            }
        }
    }

    /** Ctrl as the event saw it, with the held-key state as a fallback for a bare event. */
    private static boolean ctrlDown(InputEventAPI ev) {
        try {
            if (ev.isCtrlDown()) {
                return true;
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Fall through to the polling answer.
        }
        return safeKeyDown(Keyboard.KEY_LCONTROL) || safeKeyDown(Keyboard.KEY_RCONTROL);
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
