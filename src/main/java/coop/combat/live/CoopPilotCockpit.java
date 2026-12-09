package coop.combat.live;

import com.fs.starfarer.api.combat.ShipCommand;
import coop.ui.CoopUiLang;

/**
 * The client's cockpit decisions, kept out of the engine so they can be pinned by tests.
 *
 * <p>A puppet arena's hulls are built here, not deployed: they are fresh {@code FleetMember}s made
 * from a streamed variant, with no crew and no campaign history. Vanilla's
 * {@code FleetMember.instantiateForCombat} locks the controls of exactly such a hull
 * ({@code !canBeDeployedForCombat()} — zero crew), and {@code CombatState.giveCommand} then drops
 * every key the player presses and prints "the ship is not ready for battle, controls are locked".
 * The flag is sticky: {@code Ship.controlsLocked()} returns it without recomputing, so it never
 * clears itself. The pilot's own hull therefore has to be unlocked explicitly, or the arena is a
 * cockpit that shows a locked message instead of a battle.
 *
 * <p>Unlocking alone would let the local hull fire its own copies of weapons the authority already
 * fires (the streamed shots arrive as visuals), and would let vanilla's RMB toggle fight the
 * co-op shield intent, so the cockpit also keeps the level hold-fire flag on every puppet and
 * blocks the commands a local click turns into (the two fire commands and the shield toggle) for
 * the hull the player flies. That split — "the keys work, the guns and the shield are the
 * authority's" — is what this class decides.
 */
public final class CoopPilotCockpit {

    private CoopPilotCockpit() {
    }

    /**
     * Whether {@code netId} is the hull this client flies. A seat of zero means "no ship of ours in
     * this arena" (the observer and the not-yet-seated cases), and must never be mistaken for a
     * hull: netIds start at 1, so zero would otherwise match nothing anyway — the guard is here so
     * the rule reads as one.
     */
    static boolean isPilotHull(int seatNetId, int netId) {
        return seatNetId > 0 && seatNetId == netId;
    }

    /**
     * Whether a puppet still needs the {@code HOLD_FIRE} command this frame.
     *
     * <p>{@code Ship.advance} implements {@code HOLD_FIRE} as a <em>toggle</em>
     * ({@code holdFire = !holdFire}), so the old "send it to every ship every frame" suppression
     * flipped the flag at frame rate: half of all frames let a puppet's autofire through, and the
     * flag never settled. Only a live hull that is not already holding fire needs the command, which
     * makes the suppression level-triggered again.
     */
    static boolean needsHoldFireCommand(boolean alive, boolean hulk, boolean holdFireAlready) {
        return alive && !hulk && !holdFireAlready;
    }

    /**
     * The commands through which vanilla turns a local click into something the authority already
     * owns. The client's weapons are the authority's business, so the two fire commands are blocked
     * on the flown hull every frame; the shield toggle is blocked for the same reason — vanilla's
     * own RMB toggle ran on the same press the capture read, and the two flips cancelled
     * (0.4.2: "the shield does not come up"). The rest of the keyboard (turn, thrust, strafe, vent,
     * systems) stays alive, which is the difference between "my ship answers me" and "controls
     * locked".
     */
    static ShipCommand[] localBlockedCommands() {
        return new ShipCommand[]{
                ShipCommand.FIRE,
                ShipCommand.USE_SELECTED_GROUP,
                ShipCommand.TOGGLE_SHIELD_OR_PHASE_CLOAK,
        };
    }

    /**
     * Whether one input frame owes a fire command.
     *
     * <p>One trigger, one command. The 0.5.2 client set {@code CMD_FIRE} and {@code CMD_USE_SELECTED}
     * on the same frame and this side issued both, and vanilla maps <em>both</em> onto
     * {@code Ship.fire(true, mouseTarget, amount)} — whose body is a single
     * {@code selected.advance(fire, target, amount)} ({@code starfarer_obf.jar}, {@code Ship.fire} at
     * offset 0). Two commands per frame therefore ran the same weapon group's {@code advance} twice
     * with the same dt, so every weapon's cooldown fell at double speed: the pilot's guns fired at
     * ~2x the vanilla rate while nothing about the ship looked wrong. The bits are aliases now, and
     * an older client that still sends both is collapsed here rather than trusted.
     */
    static boolean firesThisFrame(boolean fireBit, boolean useSelectedBit) {
        return fireBit || useSelectedBit;
    }

    /** What the HUD calls a pilot's hull when the seat names one that has not streamed in yet. */
    static String noShipLabel() {
        return CoopUiLang.tr("ship not here yet", "корабль ещё не пришёл");
    }

    /**
     * The one line the arena HUD shows a pilot. It names the ship, states plainly that command
     * points and fleet orders do not exist on this side (the arena has no fleet to command: every
     * hull is a projection of the authority's battle), and names the two keys that do something.
     *
     * <p>Without that clause the player reads the vanilla command bar — 0 deployment points, no
     * objectives — as "I have 0 command points", which is true and meaningless here, and is exactly
     * the report this line answers.
     */
    static String pilotStatusLine(String shipLabel, String pauseSuffix) {
        String name = shipLabel == null || shipLabel.isBlank() ? noShipLabel() : shipLabel;
        String suffix = pauseSuffix == null ? "" : pauseSuffix;
        return CoopUiLang.tr(
                "LIVE CO-OP | Ship: " + name
                        + " | No command points here - the host commands this battle"
                        + " | [X] Switch ship ([F8] works too) | [Space] Pause" + suffix,
                "КООП БОЙ | Корабль: " + name
                        + " | Очков командования здесь нет — боем командует хост"
                        + " | [X] Сменить корабль (можно [F8]) | [Space] Пауза" + suffix);
    }
}
