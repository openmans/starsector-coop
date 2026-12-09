package coop.combat.live;

import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.BattleCreationContext;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;

import java.util.Set;

/**
 * Marks the throwaway fleets an arena is started with, on the engine side.
 *
 * <p>Two jobs, both about telling an arena apart from a real campaign battle:
 *
 * <ul>
 *   <li><b>The starter marker</b> - vanilla's {@code CombatFleetManager.addFleetMember} promotes the
 *       first deployed member that is {@code owner == 0}, <b>not</b> {@code isAlly()} and
 *       {@code isFlagship()} to {@code CombatEngine.getPlayerShip()}. The AI-ally arena opens with a
 *       throwaway marker hull on each side only so {@code startBattle} has a fleet to start; when
 *       that marker is promoted, the observer's HUD and camera read as "I am flying the host
 *       commander's flagship" - a hull the observer does not own and must not see as theirs. The
 *       ally flag alone is what blocks the promotion, and it is the only flag {@link #neutralise}
 *       sets: the marker stays the fleet's flagship on purpose, because battle creation expects one.
 *   <li><b>The arena tag</b> - {@link #markArenaFleet} stamps {@link #ARENA_FLEET_TAG} on both
 *       fleets the arena was created with. The engine's {@code BattleCreationContext} keeps naming
 *       those fleets for as long as the battle runs, which is exactly what the session flag does
 *       <em>not</em> do: an inbound {@code BATTLE_END}, a dead link or the arena watchdog can close
 *       the session while the engine is still in the battle, and the leftover frames then looked
 *       like a real campaign battle (a second {@code BATTLE_BEGIN} for the same fight, with the
 *       arena's dummy fleet as the enemy). {@link CoopArenaGuard} is the decision that consumes
 *       this; {@link #isArenaBattle} is the read.
 * </ul>
 *
 * <p>Every engine touch is guarded: a marker that cannot be read must degrade to "not an arena"
 * (a real battle is still announced) rather than take the frame - or the launch - down.
 */
public final class CoopArenaMarker {

    /**
     * Engine-side memory flag on both of an arena's throwaway fleets. A {@code $} key, like vanilla's
     * own {@code MemFlags}, so it reads as engine memory rather than as a campaign rule id.
     */
    public static final String ARENA_FLEET_TAG = "$coopArenaFleet";

    /**
     * The exact names the arenas create their fleets with. Only a fallback for {@link #ARENA_FLEET_TAG}
     * (a fleet whose memory refused the write still gets recognised): no campaign fleet is called any
     * of these, and the match is exact, never a substring.
     */
    private static final Set<String> ARENA_FLEET_NAMES = Set.of(
            "Co-op Live", "Opposing", "PvP Duel", "PvP Opponent", "Sandbox Range", "Sparring Target");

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

    /** Tags one of an arena's throwaway fleets. Never throws; a refusal only costs the fallback. */
    public static void markArenaFleet(CampaignFleetAPI fleet) {
        if (fleet == null) {
            return;
        }
        try {
            MemoryAPI memory = fleet.getMemoryWithoutUpdate();
            if (memory != null) {
                memory.set(ARENA_FLEET_TAG, true);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // The name fallback in CoopArenaGuard still recognises this fleet.
        }
    }

    /** True when {@code fleet} is one of an arena's throwaway fleets. Never throws. */
    public static boolean isArenaFleet(CampaignFleetAPI fleet) {
        if (fleet == null) {
            return false;
        }
        try {
            MemoryAPI memory = fleet.getMemoryWithoutUpdate();
            return memory != null && memory.getBoolean(ARENA_FLEET_TAG);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * True when this combat frame's battle is an arena, read off the engine's own battle context.
     * Independent of any session state: that is the whole point - the fleets outlive the session.
     */
    public static boolean isArenaBattle(CombatEngineAPI engine) {
        try {
            BattleCreationContext context = engine == null ? null : engine.getContext();
            if (context == null) {
                return false;
            }
            return isArenaFleet(context.getPlayerFleet()) || isArenaFleet(context.getOtherFleet());
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * The fallback: the frame's own fleets are named like an arena's. Same source (the battle
     * context), same guards, no session state.
     */
    public static boolean isArenaBattleByName(CombatEngineAPI engine) {
        try {
            BattleCreationContext context = engine == null ? null : engine.getContext();
            if (context == null) {
                return false;
            }
            return isArenaFleetName(nameOf(context.getPlayerFleet()))
                    || isArenaFleetName(nameOf(context.getOtherFleet()));
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** Exact match on one of the arena fleets' names - never a substring of a player's fleet name. */
    public static boolean isArenaFleetName(String fleetName) {
        return fleetName != null && ARENA_FLEET_NAMES.contains(fleetName.trim());
    }

    private static String nameOf(CampaignFleetAPI fleet) {
        try {
            return fleet == null ? "" : fleet.getName();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }
}
