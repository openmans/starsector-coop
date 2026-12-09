package coop.combat.live;

import com.fs.starfarer.api.combat.ShipSystemAPI;

/**
 * The phase-cloak decisions both sides of a co-op battle need, kept out of the engine so they can be
 * pinned by tests. Two questions live here.
 *
 * <h2>1. Is the pilot's "phase on" intent already satisfied? (authority)</h2>
 *
 * <p>{@link CoopRemotePilotShipAI} holds the right mouse button as a level request and only issues
 * {@code TOGGLE_SHIELD_OR_PHASE_CLOAK} when the hull disagrees with it. Which answer counts as
 * "agrees" used to be the cloak's own flags only ({@code isActive() || isOn()}); the state stream,
 * meanwhile, decides {@code FLAG_PHASED} from {@code ShipAPI.isPhased()} — the engine's own verdict
 * that the hull is on the phase layer. Those two sources can disagree: a modded or scripted cloak
 * can report no active state while the engine has the hull phased (and vanilla's own charge-up and
 * charge-down windows are exactly the moments the two read differently). When they disagree the AI
 * re-toggles a hull that is already phased — a genuine off-then-on flicker every
 * {@link CoopRemotePilotShipAI#SHIELD_RETRY_MILLIS}. So the intent check now reads the same two
 * engine facts the stream reads: a shield's {@code isOn()} for a shielded hull, and
 * {@code isPhased()} or the cloak being active for a phase hull.
 *
 * <h2>2. What must a puppet's cloak be told? (client)</h2>
 *
 * <p>A puppet never runs its own phase logic: the authority streams a flag and the client makes the
 * cloak show it. Two shapes have to be distinguished, which is what
 * {@link #cloakIsSeparateSystem(boolean, boolean)} is for — a phase ship whose cloak <em>is</em> its
 * system already gets the streamed system state at full effect, and forcing the cloak a second time
 * from the flag would fight that write; a hull that carries both a system and a cloak (afflictor and
 * friends) needs the flag-driven write, because the system column in the frame describes the other
 * module.
 */
public final class CoopPhasePresentation {

    /** The state a puppet's cloak is forced into for a phased/unphased hull. */
    public static final ShipSystemAPI.SystemState PHASED_STATE = ShipSystemAPI.SystemState.ACTIVE;

    /** And for a hull the authority says is not phased. */
    public static final ShipSystemAPI.SystemState UNPHASED_STATE = ShipSystemAPI.SystemState.IDLE;

    /** Effect level written with the state: a phased hull is fully phased, not mid-animation. */
    public static final float PHASED_EFFECT = 1f;

    /** Effect level for the unphased case. */
    public static final float UNPHASED_EFFECT = 0f;

    private CoopPhasePresentation() {
    }

    /** The {@code forceState} state for a phase flag. */
    public static ShipSystemAPI.SystemState stateFor(boolean phased) {
        return phased ? PHASED_STATE : UNPHASED_STATE;
    }

    /** The {@code forceState} progress for a phase flag. */
    public static float effectFor(boolean phased) {
        return phased ? PHASED_EFFECT : UNPHASED_EFFECT;
    }

    /**
     * Whether the right-mouse-button phase/shield request is already what the hull does.
     *
     * @param hasShield   the hull has a real shield (not {@code ShieldType.NONE})
     * @param shieldOn    that shield is up
     * @param hullPhased  {@code ShipAPI.isPhased()} — the engine's phase-layer verdict
     * @param cloakActive the phase cloak reports an active state ({@code isActive()})
     */
    public static boolean intentSatisfied(boolean hasShield, boolean shieldOn,
                                         boolean hullPhased, boolean cloakActive) {
        if (hasShield) {
            return shieldOn;
        }
        return hullPhased || cloakActive;
    }

    /**
     * Whether the flag has to drive the cloak separately, i.e. the hull has a cloak that is not the
     * system the frame's system column describes. A hull without a cloak needs nothing; a hull whose
     * cloak is its system is already driven by the streamed system state.
     */
    public static boolean cloakIsSeparateSystem(boolean hasPhaseCloak, boolean cloakIsShipSystem) {
        return hasPhaseCloak && !cloakIsShipSystem;
    }

    /**
     * Whether the hull's F key ({@code CMD_USE_SYSTEM}) and its phase button are the <em>same</em>
     * control, because the cloak <em>is</em> the ship's system.
     *
     * <p>On such a hull two writers would reach one cloak: the level-triggered phase intent (right
     * mouse button) and {@code USE_SYSTEM} (F). A pilot who presses F while not holding the button
     * phases — and the intent, which correctly sees "the button is not held", toggles the cloak
     * straight back off on its next retry window: in game, F flashes the cloak instead of flying the
     * hull. So on these hulls F is folded into the phase intent (client) and the raw
     * {@code USE_SYSTEM} is not forwarded (authority), which leaves exactly one owner for the cloak.
     */
    public static boolean systemIsPhaseCloak(boolean hasPhaseCloak, boolean cloakIsShipSystem) {
        return hasPhaseCloak && cloakIsShipSystem;
    }
}
