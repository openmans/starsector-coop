package coop.combat.live;

import com.fs.starfarer.api.combat.ShieldAPI;
import com.fs.starfarer.api.combat.ShipAIConfig;
import com.fs.starfarer.api.combat.ShipAIPlugin;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import coop.combat.live.CoopCombatNetCodec.PilotInput;
import coop.util.CoopLog;

import java.util.List;
import java.util.Objects;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;

/**
 * Authority-side {@link ShipAIPlugin} that drives a partner's ship directly from their live
 * real-time {@link PilotInput} stream.
 *
 * <p>Translates raw pilot commands into Starsector's native {@link ShipCommand} queue and world
 * {@code mouseTarget}, so turning, thrusters, strafing, Shift-follow-the-cursor, turret tracking,
 * shields, phase cloak, ship systems, venting, and fighter recall all execute with 100% authentic
 * Starsector physics.
 *
 * <p><b>Safety fallback:</b> if no input packet arrives for {@link #INPUT_TIMEOUT_MILLIS} (e.g.
 * network drop or client exit), this AI automatically hands control back to Starsector's default
 * combat AI so the partner's ship never drifts helplessly under fire.
 */
public final class CoopRemotePilotShipAI implements ShipAIPlugin {

    /** If input stops arriving for 3.5 s, the hull coasts and our AI stops issuing commands. */
    public static final long INPUT_TIMEOUT_MILLIS = 3_500L;
    /** After this long with no input at all the hull is handed to vanilla AI (a gone client). */
    public static final long VANILLA_AI_HANDOFF_MILLIS = 12_000L;

    private final ShipAPI ship;
    private final int shipNetId;
    /**
     * R5-2 M2: which client's input stream this AI follows. Null keeps the pre-R5 behaviour of
     * reading the single partner slot, so the old constructor is still exactly the 1:1 AI.
     */
    private final String playerId;
    private final CoopLiveCombatSession session;
    private final LongSupplier clockMillis;
    private final ShipwideAIFlags aiFlags = new ShipwideAIFlags();
    private final ShipAIConfig aiConfig = new ShipAIConfig();

    private int lastToggleShieldBit;
    /** Throttle for the shield-state line; 0 means "nothing logged yet". */
    private long lastShieldLogAtMillis;
    /** Throttle for the "the engine refused it" line. */
    private long lastShieldRefusalLogAtMillis;
    /** When the shield toggle was last issued: one request per {@link #SHIELD_RETRY_MILLIS}. */
    private long lastShieldCommandAtMillis;
    /**
     * How often an unanswered shield request is re-issued. Each issue is a genuine toggle of the
     * engine's shield state, so a per-frame retry would be a flicker, not persistence.
     */
    static final long SHIELD_RETRY_MILLIS = 250L;
    private int lastSelectedGroup = -1;
    private int lastAppliedAutofireMask = -1;
    /** The last time the hull's selected group was re-asserted against engine state. */
    private long lastGroupAssertAtMillis;
    /** How often a selected group the hull lost (re-grouped mid-battle) is re-issued. */
    static final long GROUP_REASSERT_MILLIS = 500L;
    /** The trigger's autofire override: see {@link CoopManualFireOverride}. */
    private final CoopManualFireOverride manualFire = new CoopManualFireOverride();
    /**
     * How a net id becomes an engine hull on the authority ({@code CoopLiveCombatAuthority::shipOfNetId}).
     * Null means "this AI cannot resolve puppets" — the unit fixtures — and then the pilot's target
     * is not written, which is exactly the pre-target behaviour.
     */
    private IntFunction<ShipAPI> shipLookup;
    /**
     * The last refused selection this hull reported, so a 60 Hz stream says why once instead of
     * sixty times a second. {@code Integer.MIN_VALUE} means "nothing refused yet".
     */
    private int lastRefusedTargetNetId = Integer.MIN_VALUE;
    private String lastRefusedReason;
    private long attachedAtMillis;
    private boolean fallbackTriggered;
    /** One-shot: the hull has been handed to vanilla AI after a long silence. */
    private boolean handedOff;

    public CoopRemotePilotShipAI(ShipAPI ship, int shipNetId,
                                 CoopLiveCombatSession session, LongSupplier clockMillis) {
        this(ship, shipNetId, null, session, clockMillis);
    }

    public CoopRemotePilotShipAI(ShipAPI ship, int shipNetId, String playerId,
                                 CoopLiveCombatSession session, LongSupplier clockMillis) {
        this.ship = Objects.requireNonNull(ship, "ship");
        this.shipNetId = shipNetId;
        this.playerId = playerId == null || playerId.isBlank() ? null : playerId.trim();
        this.session = Objects.requireNonNull(session, "session");
        this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
        this.attachedAtMillis = this.clockMillis.getAsLong();
    }

    /** Wall-clock gap between two advance() calls above which the game was paused, not lagging. */
    private static final long RESUME_GAP_MILLIS = 500L;
    private long lastAdvanceAtMillis;
    /** Wall clock of the last resume from a pause; the timeout counts from here, not from the pause. */
    private long resumeAnchorMillis;

    /** The last target net id this AI wrote to the hull, so a change is one log line. */
    private int appliedTargetNetId;
    /** When the desired target was last re-asserted on a hull that had lost it. */
    private long lastTargetAssertAtMillis;
    /** How often a target the hull dropped (destroyed, re-grouped) is written back. */
    static final long TARGET_REASSERT_MILLIS = 500L;

    public int shipNetId() {
        return shipNetId;
    }

    /**
     * Wires the authority's net-id map in. Called once, right after the AI is attached to a hull;
     * without it the pilot's target is simply not replicated (the mod's own unit fixtures run that
     * way), while everything else on this path keeps working.
     */
    public void setShipLookup(IntFunction<ShipAPI> lookup) {
        this.shipLookup = lookup;
    }

    /** The client whose input stream this AI follows; null for the pre-R5 partner slot. */
    public String playerId() {
        return playerId;
    }

    public boolean isFallbackTriggered() {
        return fallbackTriggered;
    }

    @Override
    public void advance(float amount) {
        if (!ship.isAlive() || ship.isHulk()) {
            return;
        }
        long now = clockMillis.getAsLong();
        // A pause menu stops calling advance() altogether while the wall clock keeps running, so the
        // first frame after unpausing looked like a multi-second input timeout and dropped the
        // partner's ship to the vanilla AI mid-fight. A long gap between our own frames is a pause,
        // not a dead link: re-anchor the grace clock and give the pilot a moment to resume steering.
        if (lastAdvanceAtMillis > 0L && now - lastAdvanceAtMillis > RESUME_GAP_MILLIS) {
            resumeAnchorMillis = now;
            CoopLog.info(CoopRemotePilotShipAI.class,
                    "Coop remote pilot resumed after a pause (ship netId=" + shipNetId + ")");
        }
        lastAdvanceAtMillis = now;
        // Only this client's stream: another pilot's packet must never time this ship out, keep it
        // alive, or steer it. Null playerId reads the single partner slot (pre-R5).
        PilotInput input = playerId == null
                ? session.latestPilotInput() : session.latestPilotInput(playerId);
        long lastInputAt = playerId == null
                ? session.latestPilotInputAtMillis() : session.latestPilotInputAtMillis(playerId);

        // Give the client up to 8 seconds on initial spawn to load the combat arena before timing out
        long graceAnchor = Math.max(lastInputAt > 0L ? lastInputAt : attachedAtMillis, resumeAnchorMillis);
        long timeout = lastInputAt > 0L ? INPUT_TIMEOUT_MILLIS : 8_000L;
        if (now - graceAnchor > timeout) {
            // A trigger that was held when the link died must not leave the group disarmed: the hull
            // is about to coast or go back to the vanilla AI, and autofire has to be its own again.
            releaseTrigger();
            // Coast first, hand off later. Dropping the hull to vanilla AI the moment a packet is a
            // few seconds late is what made a pilot lose the ship for good: the AI object is removed
            // by resetDefaultAI() and cannot put itself back, so the hull kept flying itself - and
            // raising its own shields - while the pilot was still sending input.
            if (!fallbackTriggered) {
                fallbackTriggered = true;
                CoopLog.info(CoopRemotePilotShipAI.class,
                        "Coop remote pilot input timed out for ship netId=" + shipNetId
                                + "; the hull coasts until input resumes");
            }
            if (now - graceAnchor > VANILLA_AI_HANDOFF_MILLIS) {
                if (!handedOff) {
                    handedOff = true;
                    CoopLog.info(CoopRemotePilotShipAI.class,
                            "Coop remote pilot gone for " + VANILLA_AI_HANDOFF_MILLIS
                                    + " ms; handing ship netId=" + shipNetId + " to vanilla AI");
                    try {
                        ship.resetDefaultAI();
                    } catch (RuntimeException | LinkageError ignored) {
                    }
                }
            }
            return;
        }
        if (input == null) {
            return;
        }
        // Only commands addressed to this ship. A zero id used to act as a wildcard, so a packet
        // left over from before the pilot was assigned could steer whatever ship came next.
        if (input.shipNetId() != shipNetId) {
            return;
        }
        applyInput(input);
    }

    /** Pure input-to-ShipCommand translation (package-visible for deterministic unit tests). */
    void applyInput(PilotInput input) {
        if (ship.getMouseTarget() != null) {
            ship.getMouseTarget().set(input.mouseX(), input.mouseY());
        }
        int mask = input.commandMask();
        // Shift-follow: vanilla turns the hull toward the cursor and accelerates once it is roughly
        // pointed there. The world-space mouse target is already set above, so turrets keep tracking
        // the same point while the hull swings around.
        if ((mask & CoopCombatNetCodec.CMD_FOLLOW_CURSOR) != 0) {
            int follow = cursorFollowMask(ship.getFacing(),
                    ship.getLocation().x, ship.getLocation().y, input.mouseX(), input.mouseY());
            if ((follow & CoopCombatNetCodec.CMD_TURN_LEFT) != 0) {
                ship.giveCommand(ShipCommand.TURN_LEFT, null, 0);
            }
            if ((follow & CoopCombatNetCodec.CMD_TURN_RIGHT) != 0) {
                ship.giveCommand(ShipCommand.TURN_RIGHT, null, 0);
            }
            if ((follow & CoopCombatNetCodec.CMD_ACCEL) != 0) {
                ship.giveCommand(ShipCommand.ACCELERATE, null, 0);
            }
        }
        if ((mask & CoopCombatNetCodec.CMD_ACCEL) != 0) {
            ship.giveCommand(ShipCommand.ACCELERATE, null, 0);
        }
        if ((mask & CoopCombatNetCodec.CMD_BACK) != 0) {
            ship.giveCommand(ShipCommand.ACCELERATE_BACKWARDS, null, 0);
        }
        if ((mask & CoopCombatNetCodec.CMD_DECEL) != 0) {
            ship.giveCommand(ShipCommand.DECELERATE, null, 0);
        }
        if ((mask & CoopCombatNetCodec.CMD_TURN_LEFT) != 0) {
            ship.giveCommand(ShipCommand.TURN_LEFT, null, 0);
        }
        if ((mask & CoopCombatNetCodec.CMD_TURN_RIGHT) != 0) {
            ship.giveCommand(ShipCommand.TURN_RIGHT, null, 0);
        }
        if ((mask & CoopCombatNetCodec.CMD_STRAFE_LEFT) != 0) {
            ship.giveCommand(ShipCommand.STRAFE_LEFT, null, 0);
        }
        if ((mask & CoopCombatNetCodec.CMD_STRAFE_RIGHT) != 0) {
            ship.giveCommand(ShipCommand.STRAFE_RIGHT, null, 0);
        }
        if ((mask & CoopCombatNetCodec.CMD_VENT) != 0) {
            ship.giveCommand(ShipCommand.VENT_FLUX, null, 0);
        }
        if ((mask & CoopCombatNetCodec.CMD_USE_SYSTEM) != 0 && !systemIsPhaseCloak(ship)) {
            ship.giveCommand(ShipCommand.USE_SYSTEM, null, 0);
        }
        if ((mask & CoopCombatNetCodec.CMD_HOLD_FIRE) != 0) {
            ship.giveCommand(ShipCommand.HOLD_FIRE, null, 0);
        }
        if ((mask & CoopCombatNetCodec.CMD_PULL_FIGHTERS) != 0) {
            ship.giveCommand(ShipCommand.PULL_BACK_FIGHTERS, null, 0);
        }

        // Level-triggered shield / phase sync (immune to dropped UDP packets)
        if ((mask & CoopCombatNetCodec.CMD_SHIELD_HAS_DESIRED) != 0) {
            boolean wantOn = (mask & CoopCombatNetCodec.CMD_SHIELD_DESIRED_ON) != 0;
            boolean currentlyOn = isShieldOrPhaseActive(ship);
            if (wantOn != currentlyOn) {
                long nowMillis = clockMillis.getAsLong();
                // One toggle per SHIELD_RETRY_MILLIS. Every issue really flips the engine's shield
                // state, so re-sending the request every frame while the engine refuses it (flux
                // overloaded, venting, no shield fitted) used to be a 60 Hz flicker rather than a
                // retry - and the reason was invisible in the log.
                if (nowMillis - lastShieldCommandAtMillis >= SHIELD_RETRY_MILLIS) {
                    lastShieldCommandAtMillis = nowMillis;
                    String refusal = currentShieldRefusal(wantOn);
                    ship.giveCommand(ShipCommand.TOGGLE_SHIELD_OR_PHASE_CLOAK, null, 0);
                    // A shield that never answers is indistinguishable from an input that never
                    // arrived. One line a second, per ship, says which of the two it was.
                    if (nowMillis - lastShieldLogAtMillis > 1000L) {
                        lastShieldLogAtMillis = nowMillis;
                        CoopLog.info(CoopRemotePilotShipAI.class, "Coop remote pilot shield "
                                + (wantOn ? "up" : "down") + " for " + hullId(ship)
                                + " (was " + (currentlyOn ? "up" : "down") + ")"
                                + (refusal == null ? "" : "; the engine will refuse it: " + refusal));
                    }
                    if (refusal != null && nowMillis - lastShieldRefusalLogAtMillis > 1000L) {
                        lastShieldRefusalLogAtMillis = nowMillis;
                        CoopLog.info(CoopRemotePilotShipAI.class, "Coop remote pilot cannot raise the"
                                + " shield of " + hullId(ship) + ": " + refusal
                                + " - the click did reach the authority, so this is the engine's"
                                + " answer, not a lost packet");
                    }
                }
            }
        } else {
            int toggleBit = mask & CoopCombatNetCodec.CMD_SHIELD_TOGGLE;
            if (toggleBit != 0 && lastToggleShieldBit == 0) {
                ship.giveCommand(ShipCommand.TOGGLE_SHIELD_OR_PHASE_CLOAK, null, 0);
            }
            lastToggleShieldBit = toggleBit;
        }

        // Weapon groups selection & autofire state. The selected group is what the trigger fires —
        // Ship.fire() advances only this hull's *selected* group, and the group argument of the FIRE
        // command is ignored by the engine — so this is the line that makes "switch to group 3 and
        // shoot" mean anything on this side.
        List<WeaponGroupAPI> groups = ship.getWeaponGroupsCopy();
        int groupCount = groups == null ? 0 : groups.size();
        long groupNowMillis = clockMillis.getAsLong();
        boolean triggerHeld = (mask & (CoopCombatNetCodec.CMD_FIRE
                | CoopCombatNetCodec.CMD_USE_SELECTED)) != 0;
        int pilotGroup = input.selectedGroup();
        // The group the trigger will fire: the pilot's choice, or the first group when a stale index
        // no longer exists on this hull. Selecting anything else would fire the wrong guns.
        int triggerGroup = triggerGroupIndex(pilotGroup, groupCount);
        if (triggerGroup >= 0) {
            WeaponGroupAPI wanted = groups.get(triggerGroup);
            boolean changed = triggerGroup != lastSelectedGroup;
            // The hull's selected group is engine state: a destroyed weapon re-groups the hull and
            // clears it, and then Ship.fire() fires nothing at all. Re-assert only when it is
            // actually wrong, and at most twice a second — never one command per frame.
            boolean stale = triggerHeld && wanted != null && ship.getSelectedGroupAPI() != wanted
                    && groupNowMillis - lastGroupAssertAtMillis >= GROUP_REASSERT_MILLIS;
            if (changed || stale) {
                lastSelectedGroup = triggerGroup;
                lastGroupAssertAtMillis = groupNowMillis;
                ship.giveCommand(ShipCommand.SELECT_GROUP, null, triggerGroup);
                if (changed) {
                    CoopLog.info(CoopRemotePilotShipAI.class, "Coop remote pilot group: seat netId="
                            + shipNetId + " selected weapon group " + triggerGroup + " of " + groupCount
                            + " on " + hullId(ship) + " (client asked for " + pilotGroup
                            + ") - the trigger fires that group");
                } else {
                    CoopLog.info(CoopRemotePilotShipAI.class, "Coop remote pilot group: the hull's"
                            + " selected group was not group " + triggerGroup + " any more (re-grouped"
                            + " hull); re-selecting it for the trigger, ship netId=" + shipNetId);
                }
            }
        }
        // The trigger decides before the mask sync: the group it takes has to be remembered as
        // "was autofiring" for the release to give it back.
        CoopManualFireOverride.Step step = planTrigger(groups, triggerHeld, triggerGroup);
        applyTurnOff(groups, step);
        // Then the client's autofire switches. They never touch a group the trigger owns: a mask that
        // is one frame stale must not disarm a held trigger.
        if (groupCount > 0 && input.autofireMask() != lastAppliedAutofireMask) {
            lastAppliedAutofireMask = input.autofireMask();
            for (int i = 0; i < Math.min(groupCount, 7); i++) {
                if (manualFire.owns(i)) {
                    continue;
                }
                WeaponGroupAPI g = groups.get(i);
                if (g == null) {
                    continue;
                }
                boolean wantAuto = (input.autofireMask() & (1 << i)) != 0;
                if (wantAuto && !g.isAutofiring()) {
                    g.toggleOn();
                } else if (!wantAuto && g.isAutofiring()) {
                    g.toggleOff();
                }
            }
            CoopLog.info(CoopRemotePilotShipAI.class, "Coop remote pilot autofire: seat netId="
                    + shipNetId + " applied mask " + CoopCombatInputCapture.describeMask(
                    input.autofireMask()) + " to ship netId=" + shipNetId
                    + (manualFire.group() >= 0
                    ? " (the trigger keeps group " + manualFire.group() + " manual)" : ""));
        }
        // ... and last the group the trigger gave back, so a stale mask cannot beat the restore.
        applyTurnOn(groups, step);

        // Primary fire. ONE command per frame: CMD_FIRE and CMD_USE_SELECTED are aliases, and
        // issuing both ran `Ship.fire()` (whose whole body is `selected.advance(...)`) twice with
        // the same dt - every weapon's cooldown fell at double speed, so the pilot's guns fired at
        // ~2x the vanilla rate. See CoopPilotCockpit.firesThisFrame. The group argument is ignored
        // by the engine; the selected group is what fires, and the block above keeps it right.
        if (CoopPilotCockpit.firesThisFrame((mask & CoopCombatNetCodec.CMD_FIRE) != 0,
                (mask & CoopCombatNetCodec.CMD_USE_SELECTED) != 0)) {
            ship.giveCommand(ShipCommand.FIRE, ship.getMouseTarget(), Math.max(0, triggerGroup));
        }

        // The hull's target: vanilla picked it on the client (SHIP_TARGET_SHIP), this side just
        // writes the same selection onto the hull it actually flies. See CoopPilotTarget.
        applyTarget(input.targetNetId());
    }

    /**
     * Writes the pilot's target onto this hull: set it, clear it, or leave it alone.
     *
     * <p>The target has to be re-asserted rather than written once — vanilla's own
     * {@code WeaponGroup.advanceAuto} swaps the ship's target per weapon AI and restores it after, so
     * a hull that lost its selection (the target died, the hull re-grouped) would silently drop the
     * pilot's choice. The re-assert is throttled, because writing it every frame is pointless work
     * on a hull that already agrees.
     *
     * <p>Level-triggered state on a 60 Hz stream: a lost packet costs one frame, and a target that
     * does not resolve (a spawn frame still in flight, or a hull that is already gone) is cleared —
     * which is vanilla's own "the target died" behaviour.
     */
    private void applyTarget(int rawNetId) {
        int wanted = CoopPilotTarget.normalise(rawNetId, shipNetId);
        if (shipLookup == null) {
            // No map at all: the pilot's choice cannot be resolved on this side. One line per
            // selection, so the log says why nothing happened instead of staying silent.
            noteTargetRefusal(wanted, wanted > 0 ? "unknown" : null);
            return;
        }
        ShipAPI desired = null;
        boolean known = false;
        boolean alive = true;
        boolean hulk = false;
        if (wanted > 0) {
            try {
                desired = shipLookup.apply(wanted);
            } catch (RuntimeException | LinkageError ignored) {
                desired = null;
            }
            known = desired != null;
            if (desired != null) {
                try {
                    alive = desired.isAlive();
                    hulk = desired.isHulk();
                } catch (RuntimeException | LinkageError ignored) {
                    alive = false;
                }
                // A live hull is a target even where vanilla's own UI would refuse it: the mod's
                // cursor pick exists to aim at exactly those (a modded hull, a piece), and this side
                // only drops what cannot be aimed at at all.
                if (desired == ship || !alive || hulk) {
                    desired = null;
                }
            }
        }
        ShipAPI current;
        try {
            current = ship.getShipTarget();
        } catch (RuntimeException | LinkageError ignored) {
            return; // a hull that cannot answer is not one to write a target into
        }
        // Why the pilot's selection did not land, in the same words the client uses. An id the
        // engine has not spawned yet is "null" (retried, never treated as a clear), a wreck or an
        // untargetable hull is "not-targetable", a ship that is gone is "dead".
        noteTargetRefusal(wanted, desired == null
                ? CoopPilotTarget.refusalReason(known, alive, hulk) : null);
        int applied = desired == null ? CoopPilotTarget.NONE : wanted;
        int previousApplied = appliedTargetNetId;
        // One line per real change of the applied target. A net id that does not resolve yet (a
        // spawn frame still in flight) is not a change of the pilot's choice: it is retried on the
        // next frame instead of being logged as "none" and then back.
        if (applied != CoopPilotTarget.NONE) {
            if (CoopPilotTarget.isChange(appliedTargetNetId, applied)) {
                appliedTargetNetId = applied;
                CoopLog.info(CoopRemotePilotShipAI.class,
                        CoopPilotTarget.authorityLogLine(shipNetId, applied));
            }
        } else if (wanted == CoopPilotTarget.NONE && appliedTargetNetId != CoopPilotTarget.NONE) {
            appliedTargetNetId = CoopPilotTarget.NONE;
            CoopLog.info(CoopRemotePilotShipAI.class,
                    CoopPilotTarget.authorityLogLine(shipNetId, CoopPilotTarget.NONE));
        }
        CoopPilotTarget.Apply action = wanted > 0 && !known
                // The net id is not in this engine yet (a spawn frame still in flight): the pilot's
                // choice is not wrong, the hull just cannot hold it. Keep what it has and retry.
                ? CoopPilotTarget.Apply.KEEP
                : CoopPilotTarget.decide(wanted, desired != null, current == desired);
        if (action == CoopPilotTarget.Apply.KEEP) {
            return;
        }
        long now = clockMillis.getAsLong();
        // A change of the pilot's selection is written at once; only re-asserting a target the hull
        // dropped (its own AI took it, a re-grouped hull cleared it) is throttled.
        boolean selectionChanged = appliedTargetNetId != previousApplied;
        if (action == CoopPilotTarget.Apply.SET && !selectionChanged && current != null
                && lastTargetAssertAtMillis != 0L
                && now - lastTargetAssertAtMillis < TARGET_REASSERT_MILLIS) {
            return;
        }
        lastTargetAssertAtMillis = now;
        try {
            ship.setShipTarget(desired);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopRemotePilotShipAI.class,
                    "Coop remote pilot could not set a target on ship netId=" + shipNetId, ex);
        }
    }

    /**
     * Says once why the pilot's selection could not be applied, and once when it can again.
     *
     * <p>A refusal is level-triggered state on a 60 Hz stream, so the line is written on a change of
     * the refused target or of its reason — never every frame. {@code reason == null} means "this
     * selection is fine", which only clears the latch.
     */
    private void noteTargetRefusal(int wantedNetId, String reason) {
        if (reason == null) {
            lastRefusedTargetNetId = Integer.MIN_VALUE;
            lastRefusedReason = null;
            return;
        }
        if (wantedNetId == lastRefusedTargetNetId && reason.equals(lastRefusedReason)) {
            return;
        }
        lastRefusedTargetNetId = wantedNetId;
        lastRefusedReason = reason;
        CoopLog.info(CoopRemotePilotShipAI.class,
                CoopPilotTarget.refusalLogLine(shipNetId, wantedNetId, reason));
    }

    /** Gives the trigger's group its autofire back (if it had any) and forgets the trigger. */
    private void releaseTrigger() {
        try {
            applyTurnOn(ship.getWeaponGroupsCopy(), manualFire.release());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopRemotePilotShipAI.class,
                    "Coop remote pilot could not release the trigger on ship netId=" + shipNetId, ex);
        }
    }

    /**
     * Which weapon group the trigger fires. The client names the group the player selected; a hull
     * with no groups has none, and a stale index (a group removed by a refit mid-battle) falls back
     * to the first, exactly like vanilla's "0 or the selected group".
     */
    static int triggerGroupIndex(int selectedGroup, int groupCount) {
        if (groupCount <= 0) {
            return -1;
        }
        return selectedGroup >= 0 && selectedGroup < groupCount ? selectedGroup : 0;
    }

    /**
     * One frame of the trigger: takes its group out of autofire while it is held, so the group
     * advances down {@code WeaponGroup.advance}'s manual branch (the only one that honours the fire
     * flag) and aims at the pilot's mouse point.
     */
    private CoopManualFireOverride.Step planTrigger(List<WeaponGroupAPI> groups, boolean triggerHeld,
                                                    int triggerGroup) {
        try {
            WeaponGroupAPI group = groups != null && triggerGroup >= 0 && triggerGroup < groups.size()
                    ? groups.get(triggerGroup) : null;
            // The selected group itself is made right by applyInput's group block: Ship.fire()
            // advances only that group, and the group argument of the FIRE command is ignored.
            return manualFire.tick(triggerHeld, triggerGroup, group != null && group.isAutofiring());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopRemotePilotShipAI.class,
                    "Coop remote pilot could not apply the trigger on ship netId=" + shipNetId, ex);
            return CoopManualFireOverride.Step.NONE;
        }
    }

    /** Frees the trigger's group. Said once per engage: it is the line that proves fire can reach a weapon. */
    private void applyTurnOff(List<WeaponGroupAPI> groups, CoopManualFireOverride.Step step) {
        if (step == null || groups == null || step.groupToTurnOff() < 0
                || step.groupToTurnOff() >= groups.size()) {
            return;
        }
        try {
            WeaponGroupAPI g = groups.get(step.groupToTurnOff());
            if (g != null && g.isAutofiring()) {
                g.toggleOff();
                CoopLog.info(CoopRemotePilotShipAI.class, "Coop remote pilot trigger: firing group "
                        + step.groupToTurnOff() + " manually on ship netId=" + shipNetId
                        + " (its autofire is off while the trigger is held)");
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopRemotePilotShipAI.class,
                    "Coop remote pilot could not free weapon group " + step.groupToTurnOff(), ex);
        }
    }

    /** Gives a group its autofire back. */
    private void applyTurnOn(List<WeaponGroupAPI> groups, CoopManualFireOverride.Step step) {
        if (step == null || groups == null || step.groupToTurnOn() < 0
                || step.groupToTurnOn() >= groups.size()) {
            return;
        }
        try {
            WeaponGroupAPI g = groups.get(step.groupToTurnOn());
            if (g != null && !g.isAutofiring()) {
                g.toggleOn();
                // The mask the client keeps sending is the authority's stream echoing our own
                // toggle; the next change has to be applied, not compared against a stale copy.
                lastAppliedAutofireMask = -1;
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopRemotePilotShipAI.class,
                    "Coop remote pilot could not restore autofire of weapon group "
                            + step.groupToTurnOn(), ex);
        }
    }

    /**
     * The command subset one Shift-follow frame needs. Pure and package-private so the geometry is
     * testable without a ship: the mouse point is already in world coordinates, and the angle is
     * relative to the hull's facing, normalised to [-180, 180].
     *
     * <ul>
     *   <li>|angle| &gt; 5° — turn toward the target (left for positive, right for negative);</li>
     *   <li>|angle| &lt; 45° — accelerate: the bow is close enough to the cursor to commit.</li>
     * </ul>
     */
    static int cursorFollowMask(float facingDeg, float shipX, float shipY,
                                float mouseX, float mouseY) {
        float targetDeg = (float) Math.toDegrees(Math.atan2(mouseY - shipY, mouseX - shipX));
        float delta = normalizeAngleDelta(targetDeg - facingDeg);
        int mask = 0;
        if (delta > 5f) {
            mask |= CoopCombatNetCodec.CMD_TURN_LEFT;
        } else if (delta < -5f) {
            mask |= CoopCombatNetCodec.CMD_TURN_RIGHT;
        }
        if (Math.abs(delta) < 45f) {
            mask |= CoopCombatNetCodec.CMD_ACCEL;
        }
        return mask;
    }

    /** Wraps an angle difference into [-180, 180). */
    static float normalizeAngleDelta(float degrees) {
        return ((degrees + 540f) % 360f) - 180f;
    }

    /**
     * Whether the hull already does what the pilot's held button asks for.
     *
     * <p>The answer comes from the same two engine facts the state stream uses to decide
     * {@code FLAG_PHASED} and {@code FLAG_SHIELD_ON}: {@code ShieldAPI.isOn()} for a shielded hull, and
     * {@code ShipAPI.isPhased()} (with the cloak's own {@code isActive()} as the charge-up/down
     * window) for a phase hull. Reading only the cloak's flags made the two sides disagree for a hull
     * the engine already had on the phase layer but whose system reported no active state — and the
     * disagreement re-toggled a phased hull every {@link #SHIELD_RETRY_MILLIS}, which reads in game
     * as a phase cloak that will not stay on. See {@link CoopPhasePresentation}.
     */
    private static boolean isShieldOrPhaseActive(ShipAPI ship) {
        ShieldAPI shield = ship.getShield();
        boolean hasShield = shield != null && shield.getType() != ShieldAPI.ShieldType.NONE;
        ShipSystemAPI phase = ship.getPhaseCloak();
        boolean cloakActive;
        try {
            cloakActive = phase != null && phase.isActive();
        } catch (RuntimeException | LinkageError ex) {
            cloakActive = false;
        }
        return CoopPhasePresentation.intentSatisfied(hasShield, hasShield && shield.isOn(),
                safeIsPhased(ship), cloakActive);
    }

    /** {@code ShipAPI.isPhased()} without letting a hostile hull break the frame. */
    private static boolean safeIsPhased(ShipAPI ship) {
        try {
            return ship.isPhased();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * Whether this hull's F key and its phase button are one control (the cloak is the system). For
     * those hulls {@code USE_SYSTEM} is not forwarded: the cloak has a single owner, the
     * level-triggered phase intent. An older client that still sends the bit is covered here, so the
     * flicker fix does not depend on both ends being the same build.
     */
    private static boolean systemIsPhaseCloak(ShipAPI ship) {
        try {
            ShipSystemAPI cloak = ship.getPhaseCloak();
            ShipSystemAPI system = ship.getSystem();
            // "The cloak is the ship's system" also covers a hull that reports no system at all: F
            // has nothing else to do there, and suppressing it is harmless.
            return CoopPhasePresentation.systemIsPhaseCloak(cloak != null,
                    cloak != null && (system == null || cloak == system));
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * Why the engine is about to say no to "shield up", or null when nothing stands in the way.
     *
     * <p>Pure on purpose: the three refusals the engine applies ({@code Ship.advance} skips the
     * command for a hulk, a hull without a shield or phase cloak, and a flux tracker that cannot
     * use shields) are exactly what a live report needs told apart from "the packet never arrived".
     * Package-visible for tests.
     */
    static String shieldRefusalReason(boolean hasShieldOrPhase, boolean fluxBusy, boolean hulk,
                                      boolean wantOn) {
        if (!wantOn) {
            return null;
        }
        if (hulk) {
            return "the hull is a wreck";
        }
        if (!hasShieldOrPhase) {
            return "this hull has no shield and no phase cloak";
        }
        if (fluxBusy) {
            return "its flux tracker is overloaded or venting";
        }
        return null;
    }

    /** {@link #shieldRefusalReason} applied to the ship this AI flies. */
    private String currentShieldRefusal(boolean wantOn) {
        try {
            ShieldAPI shield = ship.getShield();
            boolean hasShield = shield != null && shield.getType() != ShieldAPI.ShieldType.NONE;
            boolean hasPhase = ship.getPhaseCloak() != null;
            boolean fluxBusy = ship.getFluxTracker() != null
                    && ship.getFluxTracker().isOverloadedOrVenting();
            return shieldRefusalReason(hasShield || hasPhase, fluxBusy, ship.isHulk(), wantOn);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private static String hullId(ShipAPI ship) {
        try {
            return ship.getHullSpec() == null ? "?" : ship.getHullSpec().getHullId();
        } catch (RuntimeException | LinkageError ex) {
            return "?";
        }
    }

    @Override
    public void setDoNotFireDelay(float amount) {
    }

    @Override
    public void forceCircumstanceEvaluation() {
    }

    @Override
    public boolean needsRefit() {
        return false;
    }

    @Override
    public ShipwideAIFlags getAIFlags() {
        return aiFlags;
    }

    @Override
    public void cancelCurrentManeuver() {
    }

    @Override
    public ShipAIConfig getConfig() {
        return aiConfig;
    }
}
