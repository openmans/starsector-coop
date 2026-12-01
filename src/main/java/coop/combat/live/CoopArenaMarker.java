package coop.combat.live;

import com.fs.starfarer.api.fleet.FleetMemberAPI;

/**
 * The two flags that keep the arena's starter marker out of the cockpit.
 *
 * <p>Vanilla's {@code CombatFleetManager.addFleetMember} promotes the first deployed member that is
 * {@code owner == 0}, <b>not</b> {@code isAlly()} and {@code isFlagship()} to
 * {@code CombatEngine.getPlayerShip()}. The AI-ally arena opens with a throwaway marker hull on each
 * side only so {@code startBattle} has a fleet to start; when that marker is promoted, the observer's
 * HUD and camera read as "I am flying the host commander's flagship" - a hull the observer does not
 * own and must not see as theirs.
 *
 * <p>The ally flag alone is what blocks the promotion, and it is the only flag this sets: the marker
 * stays the fleet's flagship on purpose, because battle creation expects one, and a flagship the
 * player does not fly is harmless.
 */
public final class CoopArenaMarker {

    private CoopArenaMarker() {
    }

    /** Makes {@code member} ineligible for vanilla's player-ship promotion. Never throws. */
    public static void neutralise(FleetMemberAPI member) {
        if (member == null) {
            return;
        }
        try {
            member.setAlly(true);
        } catch (RuntimeException | LinkageError ignored) {
            // A member that refuses the flag is still removed by the client's sweep; a launch must
            // not fail over a cosmetic marker.
        }
    }
}
