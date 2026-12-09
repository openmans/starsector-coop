package coop.combat.live;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.BattleCreationContext;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.fleet.FleetGoal;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.testing.ApiProxies;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The arena's two engine-side facts:
 *
 * <ul>
 *   <li>the starter marker must never be promoted to the player ship: vanilla's
 *       {@code CombatFleetManager} does that for a member that is owner 0, not an ally and a
 *       flagship, so the AI-ally arena flags its marker as an ally - the difference between "the
 *       observer watches the battle" and "the observer is stuck to the dummy commander's ship";
 *   <li>both throwaway fleets carry {@link CoopArenaMarker#ARENA_FLEET_TAG}, which is what lets the
 *       battle bridge call a frame an arena after the session that started it is gone.
 * </ul>
 */
class CoopArenaMarkerTest {

    @Test
    void theAllyMarkerIsFlaggedAsAnAlly() {
        List<String> calls = new ArrayList<>();
        FleetMemberAPI member = memberRecording(calls);

        CoopArenaMarker.neutralise(member);

        assertEquals(List.of("setAlly:true"), calls,
                "vanilla promotes owner-0 non-ally flagships, so the ally bit is the one that matters");
    }

    @Test
    void aMemberThatRefusesTheFlagDoesNotBreakTheArenaLaunch() {
        FleetMemberAPI member = (FleetMemberAPI) Proxy.newProxyInstance(
                CoopArenaMarkerTest.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "setAlly" -> throw new IllegalStateException("no ally flag here");
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });

        // Must not throw: a marker that cannot be flagged is swept by the client instead.
        CoopArenaMarker.neutralise(member);
    }

    @Test
    void aNullMemberIsIgnored() {
        CoopArenaMarker.neutralise(null);
    }

    // ---- the engine-side arena tag ---------------------------------------------------------------

    @Test
    void aMarkedFleetIsAnArenaFleetAndAnUnmarkedOneIsNot() {
        CampaignFleetAPI arena = fleet("Opposing");
        CampaignFleetAPI real = fleet("Pirate Raiders");

        CoopArenaMarker.markArenaFleet(arena);

        assertTrue(CoopArenaMarker.isArenaFleet(arena),
                "the tag is what keeps the arena's leftover frames out of the campaign half");
        assertFalse(CoopArenaMarker.isArenaFleet(real), "a campaign fleet must never read as an arena");
        assertFalse(CoopArenaMarker.isArenaFleet(null));
    }

    @Test
    void theEngineBattleIsAnArenaWhenEitherOfItsFleetsIsTagged() {
        CampaignFleetAPI taggedAlly = fleet("Co-op Live");
        CampaignFleetAPI taggedEnemy = fleet("Opposing");
        CampaignFleetAPI realEnemy = fleet("Pirate Raiders");
        CoopArenaMarker.markArenaFleet(taggedAlly);
        CoopArenaMarker.markArenaFleet(taggedEnemy);

        assertTrue(CoopArenaMarker.isArenaBattle(engine(context(taggedAlly, taggedEnemy))));
        // One side is enough: a tag that landed on only one of the two fleets still names the arena.
        assertTrue(CoopArenaMarker.isArenaBattle(engine(context(taggedAlly, realEnemy))));
        assertFalse(CoopArenaMarker.isArenaBattle(engine(context(fleet("Player Fleet"), realEnemy))),
                "a real campaign battle must still be announced");
    }

    @Test
    void anEngineWithNoContextOrAThrowingOneIsNotAnArena() {
        assertFalse(CoopArenaMarker.isArenaBattle(engine(null)));
        assertFalse(CoopArenaMarker.isArenaBattle(null));
        CombatEngineAPI throwing = (CombatEngineAPI) Proxy.newProxyInstance(
                CoopArenaMarkerTest.class.getClassLoader(),
                new Class<?>[]{CombatEngineAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getContext" -> throw new IllegalStateException("no context");
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        assertFalse(CoopArenaMarker.isArenaBattle(throwing));
        assertFalse(CoopArenaMarker.isArenaBattleByName(throwing));
    }

    @Test
    void aFleetThatRefusesTheTagIsStillFoundByName() {
        CampaignFleetAPI stubborn = fleetRefusingMemory("Opposing");

        CoopArenaMarker.markArenaFleet(stubborn);

        assertFalse(CoopArenaMarker.isArenaFleet(stubborn));
        assertTrue(CoopArenaMarker.isArenaBattleByName(engine(context(fleet("Co-op Live"), stubborn))));
    }

    @Test
    void theArenaNamesAreMatchedExactly() {
        assertTrue(CoopArenaMarker.isArenaFleetName("Opposing"));
        assertTrue(CoopArenaMarker.isArenaFleetName("Co-op Live"));
        assertTrue(CoopArenaMarker.isArenaFleetName("PvP Duel"));
        assertTrue(CoopArenaMarker.isArenaFleetName("PvP Opponent"));
        assertTrue(CoopArenaMarker.isArenaFleetName("Sandbox Range"));
        assertTrue(CoopArenaMarker.isArenaFleetName("Sparring Target"));
        assertFalse(CoopArenaMarker.isArenaFleetName("Opposing Pirates"), "exact match only");
        assertFalse(CoopArenaMarker.isArenaFleetName("Pirate Raiders"));
        assertFalse(CoopArenaMarker.isArenaFleetName(""));
        assertFalse(CoopArenaMarker.isArenaFleetName(null));
    }

    // ---- proxies ---------------------------------------------------------------------------------

    private static BattleCreationContext context(CampaignFleetAPI ally, CampaignFleetAPI enemy) {
        // The constructor reads Global.getSettings() (escape distances); headless there is none.
        SettingsAPI previous = Global.getSettings();
        try {
            Global.setSettings(ApiProxies.whiteSettings());
            return new BattleCreationContext(ally, FleetGoal.ATTACK, enemy, FleetGoal.ATTACK);
        } finally {
            Global.setSettings(previous);
        }
    }

    private static CombatEngineAPI engine(BattleCreationContext context) {
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CoopArenaMarkerTest.class.getClassLoader(),
                new Class<?>[]{CombatEngineAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getContext" -> context;
                    case "isInCampaign" -> context != null;
                    case "isInCampaignSim", "isSimulation" -> false;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    /** A campaign fleet with a real memory map, so {@code set}/{@code getBoolean} behave as in game. */
    private static CampaignFleetAPI fleet(String name) {
        Map<String, Object> memory = new LinkedHashMap<>();
        Object mem = memoryProxy(memory);
        return (CampaignFleetAPI) Proxy.newProxyInstance(
                CoopArenaMarkerTest.class.getClassLoader(),
                new Class<?>[]{CampaignFleetAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMemoryWithoutUpdate" -> mem;
                    case "getName" -> name;
                    case "getId" -> "fleet-" + name;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    /** A fleet whose memory refuses every write: the name fallback has to carry it. */
    private static CampaignFleetAPI fleetRefusingMemory(String name) {
        Object mem = Proxy.newProxyInstance(
                CoopArenaMarkerTest.class.getClassLoader(),
                new Class<?>[]{MemoryAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "set" -> throw new IllegalStateException("memory is read-only");
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        return (CampaignFleetAPI) Proxy.newProxyInstance(
                CoopArenaMarkerTest.class.getClassLoader(),
                new Class<?>[]{CampaignFleetAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMemoryWithoutUpdate" -> mem;
                    case "getName" -> name;
                    case "getId" -> "fleet-" + name;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static Object memoryProxy(Map<String, Object> memory) {
        return Proxy.newProxyInstance(
                CoopArenaMarkerTest.class.getClassLoader(),
                new Class<?>[]{MemoryAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "contains" -> memory.containsKey((String) args[0]);
                    case "get" -> memory.get((String) args[0]);
                    case "getBoolean" -> Boolean.TRUE.equals(memory.get((String) args[0]));
                    case "set" -> {
                        memory.put((String) args[0], args[1]);
                        yield null;
                    }
                    case "unset" -> {
                        memory.remove((String) args[0]);
                        yield null;
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static FleetMemberAPI memberRecording(List<String> calls) {
        return (FleetMemberAPI) Proxy.newProxyInstance(
                CoopArenaMarkerTest.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "setAlly" -> {
                        calls.add("setAlly:" + args[0]);
                        yield null;
                    }
                    case "setFlagship" -> {
                        calls.add("setFlagship:" + args[0]);
                        yield null;
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }
}
