package coop.combat.live;

/**
 * The pilot's <em>target</em>: how vanilla's own target selection is carried across the wire, and
 * what each side does with it. Pure — no engine types, no clocks — so the whole rule is pinned by
 * unit tests.
 *
 * <h2>Why the target travels as the engine's result, not as a click</h2>
 *
 * <p>{@code starfarer_obf.jar}, {@code CombatState}:
 *
 * <ul>
 *   <li>The right mouse button is its own action, {@code SHIP_SHIELDS}, and its handler in
 *       {@code CombatState.controlPlayerShip} (offset 1832) issues
 *       {@code TOGGLE_SHIELD_OR_PHASE_CLOAK} for the player's hull <b>unconditionally</b> — there
 *       is no "is the cursor over a ship?" test in it. So RMB never selects a target in this build,
 *       and a click over an enemy is still a shield/phase toggle.</li>
 *   <li>Selecting a target is a <em>separate</em> binding, {@code SHIP_TARGET_SHIP}, handled in
 *       {@code CombatState.processInput} (offset 6505): it takes the ship under the cursor, clears
 *       the target when the cursor is over nothing or over the player's own hull, plays
 *       {@code ui_target_reticle} and consumes its event. Its {@code setTargetShip} ends in
 *       {@code playerShip.setShipTarget(...)}.</li>
 * </ul>
 *
 * <p>Therefore the mod does not invent a click rule and cannot fight the shield: it lets vanilla
 * decide (whatever key the player has on {@code SHIP_TARGET_SHIP}) and replicates the
 * <em>outcome</em> — {@code ShipAPI.getShipTarget()} on the client's flown hull — to the
 * authority, which writes it back with {@code setShipTarget}. One input, one owner: the shield key
 * stays the mod's (see {@code CoopCombatInputCapture.preCoreInput}), the target key stays
 * vanilla's, and neither can flip the other.
 *
 * <p>Vanilla's own AI hulls are the reason the target has to be <em>re-asserted</em> rather than
 * written once: {@code WeaponGroup.advanceAuto} sets the ship's target to each weapon AI's target
 * for the length of that weapon's advance and restores the previous one afterwards, so the value
 * survives — but a hull that lost its target (target destroyed, re-grouped hull) would silently
 * stop aiming at what the pilot chose.
 */
public final class CoopPilotTarget {

    /** "No target": what the wire carries for an empty selection, and what {@code 0} net ids mean. */
    public static final int NONE = 0;

    /** What the authority should do with one input frame's target. */
    public enum Apply {
        /** Write the hull's target: a net id that resolves to a live, different hull. */
        SET,
        /** Clear the hull's target: the pilot selected nothing, or the hull is gone/self. */
        CLEAR,
        /** Nothing to do: the wanted value is already in place. */
        KEEP
    }

    private CoopPilotTarget() {
    }

    /**
     * A net id as it may be used as a target: negative, zero and "my own hull" all collapse to
     * {@link #NONE}. A ship cannot target itself, and vanilla clears the target when the selection
     * lands on the player's own hull — this is that same rule, applied to the id.
     */
    public static int normalise(int netId, int selfNetId) {
        if (netId <= 0) {
            return NONE;
        }
        return netId == selfNetId ? NONE : netId;
    }

    /** Whether a new value is worth a packet field change / a log line. */
    public static boolean isChange(int previousNetId, int nextNetId) {
        return normalise(previousNetId, NONE) != normalise(nextNetId, NONE);
    }

    /**
     * The authority's decision for one frame.
     *
     * @param wantedNetId    the pilot's choice, already normalised
     * @param resolvable     whether that net id names a live, different hull in this engine
     * @param sameAsCurrent  whether the hull's target is already the wanted object (and, for a
     *                       clear, whether the hull already has no target)
     *
     * <p>{@code resolvable == false} with a wanted id means "this id names nothing usable" — a dead
     * hull, a wreck, the pilot's own ship. An id the engine has simply not spawned yet is <em>not</em>
     * this case: {@code CoopRemotePilotShipAI} keeps the hull's current target and retries, because a
     * spawn frame still in flight must not blink the pilot's selection off for a frame.
     */
    public static Apply decide(int wantedNetId, boolean resolvable, boolean sameAsCurrent) {
        boolean wantSomething = wantedNetId > 0 && resolvable;
        if (!wantSomething) {
            return sameAsCurrent ? Apply.KEEP : Apply.CLEAR;
        }
        return sameAsCurrent ? Apply.KEEP : Apply.SET;
    }

    /** {@code target=<netId|none>}: the one spelling both log lines use. */
    public static String describeTarget(int netId) {
        return netId <= 0 ? "none" : Integer.toString(netId);
    }

    /**
     * The client's one line per target change — the grep the next live report starts with. It names
     * the seat, the new target, the hull the pilot flies and where the value came from.
     */
    public static String clientLogLine(int seatNetId, int targetNetId, String hullId) {
        return "Coop pilot target: netId=" + seatNetId + " -> target="
                + describeTarget(targetNetId) + " hull=" + (hullId == null || hullId.isBlank() ? "?" : hullId)
                + " from=click";
    }

    /** The authority's confirmation, one line per change. */
    public static String authorityLogLine(int seatNetId, int targetNetId) {
        return "Coop pilot target applied netId=" + seatNetId + " target="
                + describeTarget(targetNetId);
    }
}
