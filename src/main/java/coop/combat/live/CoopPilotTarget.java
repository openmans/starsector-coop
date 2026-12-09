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
 *       is no "is the cursor over a ship?!" test in it. So RMB never selects a target in this build,
 *       and a click over an enemy is still a shield/phase toggle.</li>
 *   <li>Selecting a target is a <em>separate</em> binding, {@code SHIP_TARGET_SHIP}, handled in
 *       {@code CombatState.processInput} (offset 6505): it takes the ship under the cursor, clears
 *       the target when the cursor is over nothing or over the player's own hull, plays
 *       {@code ui_target_reticle} and consumes its event. Its {@code setTargetShip} ends in
 *       {@code playerShip.setShipTarget(...)}.</li>
 * </ul>
 *
 * <h2>Why the pilot could only ever take his own hulls as a target (0.5.4)</h2>
 *
 * <p>Vanilla refuses a hull for two reasons before it ever writes {@code setShipTarget}: the cursor
 * has to be inside its collision radius plus 120 units ({@code processInput} offsets 3509-3521), and
 * the hull has to answer {@code Ship.isTargetable()} true (offsets 3532-3541). That method
 * ({@code Ship.isHullDamageable} at offset 0) is literally
 * {@code getHullDamageTakenMult().getModifiedValue() > 0f}:
 *
 * <pre>{ifgt 17 / iconst_0 / ireturn / 17: iconst_1 / ireturn}</pre>
 *
 * <p>and the puppet arena made every streamed hull immune by multiplying its hull damage taken by
 * <b>zero</b> ({@code CoopLiveCombatClient.configurePuppetShip}). Zero is not "a lot of armour": it
 * is "this hull cannot be hull-damaged", so {@code isTargetable()} was false for <em>every</em>
 * puppet, the target key press was dropped without a single log line, and {@code getShipTarget()}
 * on the flown hull never changed — which is exactly what the 0.5.3 session shows (66 weapon-group
 * lines, zero target lines). The client now keeps a hair of hull damage instead of a clean zero
 * (see {@code CoopLiveCombatClient.PUPPET_HULL_DAMAGE_EPSILON}), so vanilla itself picks any hull:
 * own, enemy, neutral, ally.
 *
 * <p>And because the arena can still hold a hull vanilla will not take for another reason (a wreck,
 * a piece, a modded hull that reports itself untargetable), the mod also has its <em>own</em> pick:
 * when the target key went down and vanilla still holds nothing, the hull under the cursor is taken
 * straight out of the client's net-id map and written onto the flown hull. That is the equivalent
 * of vanilla's rule without vanilla's veto, and it is what {@link #choose} decides.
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

    /**
     * How far outside a hull's collision radius the cursor still counts as "on it". Vanilla's own
     * slack in {@code CombatState.processInput} ({@code dist > radius + 120f} drops the hull,
     * offset 3516), copied so the mod's own pick agrees with what the player saw vanilla accept.
     */
    public static final float CURSOR_SLACK = 120f;

    /** What the authority should do with one input frame's target. */
    public enum Apply {
        /** Write the hull's target: a net id that resolves to a live, different hull. */
        SET,
        /** Clear the hull's target: the pilot selected nothing, or the hull is gone/self. */
        CLEAR,
        /** Nothing to do: the wanted value is already in place. */
        KEEP
    }

    /**
     * What vanilla's target field says on the flown hull this frame: nothing, a hull this arena can
     * name by net id, or a hull it cannot (a hull outside the stream — the mod must not clear the
     * pilot's selection for it).
     */
    public enum Seen {
        NONE,
        KNOWN,
        UNKNOWN
    }

    /** Why the client sent what it sent. The token in the log line is {@link #token()}. */
    public enum Reason {
        /** Vanilla (or the mod's own pick) answered the press: the value is the pilot's choice. */
        OK("ok"),
        /** The target key went down and nothing in the selection moved (pressed on empty space). */
        NO_CHANGE("no-change"),
        /** Vanilla holds a hull this arena has no net id for: the last choice is kept, not cleared. */
        LOOKUP_MISS("lookup-miss"),
        /**
         * The hull under the cursor is one of ours, vanilla refused it ({@code isTargetable} false,
         * a wreck, a piece) and the mod wrote the selection itself.
         */
        REFUSED_TARGETABLE("refused-targetable");

        private final String token;

        Reason(String token) {
            this.token = token;
        }

        public String token() {
            return token;
        }
    }

    /**
     * One frame's answer.
     *
     * @param netId            what the packet carries ({@link #NONE} for "no target")
     * @param reason           why it carries that
     * @param writeLocalTarget the mod has to write the selection onto the flown hull itself, because
     *                         vanilla refused the press
     */
    public record Choice(int netId, Reason reason, boolean writeLocalTarget) {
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
     * Whether the mod's own cursor pick may take this hull as a target.
     *
     * <p><b>The side is deliberately not consulted.</b> The whole 0.5.4 report was "only my own
     * summoned hulls", and the answer is that a pilot may put the reticle on an enemy, a neutral or
     * an ally just as well as on one of his own hulls — vanilla's own rule never looks at the owner,
     * and neither does this one. A wreck is not a target, and a hull the stream gave no net id
     * cannot travel.
     */
    public static boolean canTakeAsTarget(boolean hasNetId, boolean alive, boolean hulk) {
        return hasNetId && alive && !hulk;
    }

    /** Whether a cursor at {@code distance} from the hull's centre is on the hull. */
    public static boolean cursorHits(float distance, float collisionRadius) {
        return distance <= Math.max(0f, collisionRadius) + CURSOR_SLACK;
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

    /**
     * What this frame sends, and why.
     *
     * <p>Vanilla is the first word: if the flown hull holds a target the arena can name, that is the
     * pilot's selection and it travels unchanged. A hull the arena cannot name (a stream that has
     * not delivered it, a hull this client does not project) keeps the last choice instead of
     * clearing it behind the pilot's back.
     *
     * <p>Only a frame where the target key went down may move the selection on its own: a hull under
     * the cursor and inside the client's map is then taken even though vanilla refused it
     * ({@link Reason#REFUSED_TARGETABLE} + {@code writeLocalTarget}), a press over nothing clears,
     * and a press on the hull that is already the target clears it — vanilla's own toggle, kept so a
     * pilot can drop a target with the same key.
     *
     * @param lastNetId what the previous frame sent
     */
    public static Choice choose(Seen seen, int vanillaNetId, boolean keyPressed,
                                int underNetId, int seatNetId, int lastNetId) {
        int last = normalise(lastNetId, seatNetId);
        if (seen == Seen.UNKNOWN) {
            return new Choice(last, Reason.LOOKUP_MISS, false);
        }
        if (seen == Seen.KNOWN) {
            int id = normalise(vanillaNetId, seatNetId);
            return new Choice(id, keyPressed && id == last ? Reason.NO_CHANGE : Reason.OK, false);
        }
        if (!keyPressed) {
            return new Choice(NONE, last == NONE ? Reason.NO_CHANGE : Reason.OK, false);
        }
        int under = normalise(underNetId, seatNetId);
        if (under == NONE) {
            // Vanilla clears on a press over empty space; so do we, and the press is still the edge
            // the log line is written on.
            return new Choice(NONE, last == NONE ? Reason.NO_CHANGE : Reason.OK, false);
        }
        if (under == last) {
            // The same key on the hull already selected drops the selection, exactly as vanilla's
            // processInput does for a targetable hull.
            return new Choice(NONE, Reason.OK, false);
        }
        return new Choice(under, Reason.REFUSED_TARGETABLE, true);
    }

    /**
     * Why the authority could not use the pilot's target, or {@code null} when it could.
     *
     * <p>Every value names something the next live report can act on: {@code null} means the stream
     * has not delivered that hull yet (retried, never logged as a clear), a wreck is
     * {@code not-targetable} and a destroyed hull is {@code dead}.
     *
     * <p>Note what is <b>not</b> here: the authority does not ask {@code isTargetable()} of a live
     * hull. Vanilla's client-side veto is a UI rule, and the mod's own cursor pick exists exactly to
     * put the reticle on a hull vanilla would refuse — refusing it again on this side would make that
     * fallback pointless. All a live hull has to be is there.
     */
    public static String refusalReason(boolean resolved, boolean alive, boolean hulk) {
        if (!resolved) {
            return "null";
        }
        if (hulk) {
            return "not-targetable";
        }
        if (!alive) {
            return "dead";
        }
        return null;
    }

    /** {@code target=<netId|none>}: the one spelling every log line uses. */
    public static String describeTarget(int netId) {
        return netId <= 0 ? "none" : Integer.toString(netId);
    }

    /**
     * The client's one line per target press or change — the grep the next live report starts with.
     * It names the seat, the hull under the cursor, the hull the pilot flies, what vanilla's own
     * field said, what went on the wire and why, so "the key does nothing" can be told apart from
     * "vanilla refused the hull" and from "the arena has no such id" without another session.
     */
    public static String clientLogLine(int seatNetId, int underNetId, String hullId,
                                       int vanillaNetId, int wroteNetId, Reason reason) {
        String hull = hullId == null || hullId.isBlank() ? "?" : hullId;
        return "Coop target: seat netId=" + seatNetId
                + " under=" + describeTarget(underNetId)
                + " hull=" + hull
                + " vanilla=" + describeTarget(vanillaNetId)
                + " wrote=" + describeTarget(wroteNetId)
                + " reason=" + (reason == null ? Reason.OK.token() : reason.token());
    }

    /** The authority's confirmation, one line per change. */
    public static String authorityLogLine(int seatNetId, int targetNetId) {
        return "Coop pilot target applied netId=" + seatNetId + " target="
                + describeTarget(targetNetId);
    }

    /** The authority's refusal, one line per refused selection (not per frame). */
    public static String refusalLogLine(int seatNetId, int targetNetId, String reason) {
        return "Coop pilot target refused netId=" + seatNetId + " target="
                + describeTarget(targetNetId) + " reason=" + reason;
    }
}
