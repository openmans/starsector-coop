package coop.combat.live;

/**
 * The remote pilot's trigger, as a pure state machine over weapon-group autofire.
 *
 * <p><b>Why this exists.</b> Vanilla fires a weapon group manually only on the player's own hull:
 * {@code WeaponGroup.advance()} takes the manual branch when
 * {@code ship == CombatEngine.getPlayerShip() && ship.getAI() == null && ship.getSelectedGroup() == this},
 * and only that branch honours the fire flag. In every other case (an AI-driven hull, which is what
 * a remote pilot's ship is by definition) an <em>autofiring</em> group runs
 * {@code advanceAuto()}, where the manual flag is thrown away and the group fires only when its own
 * autofire AI decides to. Since deployed ships start with most groups on autofire, a remote pilot's
 * trigger was inert: the ship could be steered, but pressing fire did nothing at all.
 *
 * <p>The fix mirrors what vanilla's manual branch implies — while the trigger is held, the group is
 * taken out of autofire, so the group advances down the manual path and aims/fires at the mouse
 * point — and gives the original autofire state back when the trigger is released. This class only
 * decides <em>which</em> toggles a frame needs; it never touches a ship.
 */
final class CoopManualFireOverride {

    /** The toggles one frame needs: -1 means "nothing". Both can be set when switching groups. */
    record Step(int groupToTurnOff, int groupToTurnOn) {
        static final Step NONE = new Step(-1, -1);

        boolean isEmpty() {
            return groupToTurnOff < 0 && groupToTurnOn < 0;
        }
    }

    /** The group the trigger currently owns, or -1. */
    private int group = -1;
    /** Whether that group was autofiring when the trigger took it, i.e. whether it is owed back. */
    private boolean restoreAutofire;

    /**
     * One frame of the trigger.
     *
     * @param triggerHeld  the client's fire bit for this frame
     * @param groupIndex   the group the trigger fires, or -1 when the hull has no groups
     * @param autofiring   whether that group is autofiring right now
     * @return the toggles to apply before the fire command is issued
     */
    Step tick(boolean triggerHeld, int groupIndex, boolean autofiring) {
        if (!triggerHeld || groupIndex < 0) {
            return release();
        }
        if (group == groupIndex) {
            return Step.NONE;
        }
        // A group switch with the trigger held: give the old one its autofire back first, so a
        // group the pilot only brushed past does not stay silently disarmed for the rest of the fight.
        int previous = group;
        boolean previousOwed = restoreAutofire;
        group = groupIndex;
        restoreAutofire = autofiring;
        return new Step(autofiring ? groupIndex : -1,
                previous >= 0 && previousOwed ? previous : -1);
    }

    /** Gives the owned group's autofire back (if it had any) and forgets the trigger. */
    Step release() {
        if (group < 0) {
            return Step.NONE;
        }
        int owed = restoreAutofire ? group : -1;
        group = -1;
        restoreAutofire = false;
        return new Step(-1, owed);
    }

    /** The group the trigger owns this frame, or -1. The autofire sync must leave it alone. */
    int group() {
        return group;
    }

    /** Whether the trigger owns {@code groupIndex}, i.e. its autofire state is not ours to enforce. */
    boolean owns(int groupIndex) {
        return groupIndex >= 0 && groupIndex == group;
    }
}
