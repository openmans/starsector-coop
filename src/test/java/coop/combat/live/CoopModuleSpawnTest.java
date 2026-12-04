package coop.combat.live;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.combat.live.CoopCombatNetCodec.CombatInit;
import coop.combat.live.CoopCombatNetCodec.ShipSpawn;
import coop.net.CoopMessages;
import coop.testing.LogCapture;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.vector.Vector2f;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R9.1/R9.2 on the live client: a streamed station module becomes the engine-built child of its
 * parent instead of a second hull standing next to the station, and a fighter frame builds one craft
 * rather than a whole wing.
 *
 * <p>The engine here is a proxy pair - one fleet manager, one hull - because what is under test is
 * which call the client makes and what it does with the answer, not the engine's own deployment.
 */
class CoopModuleSpawnTest {

    private static final String BATTLE = "battle-modules";
    private static final int SEAT = 9;

    @Test
    void aModuleFrameBindsToTheModuleTheEngineBuiltForTheStation() throws Exception {
        CoopLiveCombatSession session = clientSession();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, new RecordingTransport(), "Alex");

        FakeHull engineBuiltChild = new FakeHull(1, "station_armor", "station_armor_a_Std");
        FakeFleet fleet = new FakeFleet();
        fleet.stationChildren = List.of(engineBuiltChild.proxy);
        CombatEngineAPI engine = engine(fleet);

        session.enqueueSpawn(station(1));
        client.onFrame(engine, 1f / 60f, List.of(), 1_000L);
        ShipAPI station = shipsByNetId(client).get(1);
        assertNotNull(station, "the station itself is an ordinary streamed hull");
        int attemptsAfterStation = fleet.shipOrWingCalls;

        session.enqueueSpawn(module(2, 1, "station_armor", "station_armor_a_Std"));
        client.onFrame(engine, 1f / 60f, List.of(), 1_100L);

        assertSame(engineBuiltChild.proxy, shipsByNetId(client).get(2),
                "the module frame must bind to the child the engine built with the station");
        assertEquals(attemptsAfterStation, fleet.shipOrWingCalls,
                "and must not spawn a second hull for it");
    }

    @Test
    void aModuleThatArrivesBeforeItsParentWaitsAndThenBinds() throws Exception {
        CoopLiveCombatSession session = clientSession();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, new RecordingTransport(), "Alex");

        FakeHull engineBuiltChild = new FakeHull(1, "station_armor", "station_armor_a_Std");
        FakeFleet fleet = new FakeFleet();
        fleet.stationChildren = List.of(engineBuiltChild.proxy);
        CombatEngineAPI engine = engine(fleet);

        // The module frame is queued first: engine ship order on the authority can name a child
        // before its station.
        session.enqueueSpawn(module(2, 1, "station_armor", "station_armor_a_Std"));
        session.enqueueSpawn(station(1));
        client.onFrame(engine, 1f / 60f, List.of(), 1_000L);

        assertSame(engineBuiltChild.proxy, shipsByNetId(client).get(2),
                "the batch is created parents-first, so the module binds in the same frame");
        assertTrue(shipsByNetId(client).containsKey(1));
        assertEquals(1, fleet.shipOrWingCalls, "one hull created: the station, no stray module");
    }

    @Test
    void aModuleWhoseParentNeverArrivesIsBuiltAsAnOrdinaryHullWithAReason() throws Exception {
        CoopLiveCombatSession session = clientSession();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, new RecordingTransport(), "Alex");

        FakeFleet fleet = new FakeFleet();
        CombatEngineAPI engine = engine(fleet);

        session.enqueueSpawn(module(31, 99, "station_armor", "station_armor_a_Std"));
        LogCapture log = LogCapture.attach(CoopLiveCombatClient.class);
        try {
            client.onFrame(engine, 1f / 60f, List.of(), 1_000L);
            assertNull(shipsByNetId(client).get(31), "while it waits, the module is not a hull");
            assertEquals(0, fleet.shipOrWingCalls, "and the engine is not asked to build it");

            client.onFrame(engine, 1f / 60f, List.of(),
                    1_000L + CoopSpawnPlan.MODULE_WAIT_MILLIS + 1L);
        } finally {
            log.detach();
        }

        assertNotNull(shipsByNetId(client).get(31),
                "after the wait the module is in the arena as an ordinary hull, not missing");
        assertEquals(1, fleet.shipOrWingCalls);
        assertTrue(log.messages().stream().anyMatch(m -> m.contains("module netId=31")
                        && m.contains("parent netId=99") && m.contains("never arrived")),
                "and the log names the parent that never came: " + log.messages());
    }

    @Test
    void theSpawnOrderOfABatchIsParentsFirst() {
        ShipSpawn child = module(2, 1, "station_armor", "station_armor_a_Std");
        ShipSpawn parent = station(1);
        assertEquals(List.of(1, 2),
                CoopSpawnPlan.creationOrder(List.of(child, parent))
                        .stream().map(ShipSpawn::netId).toList());
    }

    @Test
    void aFighterIsBuiltAsOneCraftNotAWing() {
        FakeFleet fleet = new FakeFleet();
        ShipSpawn fighter = new ShipSpawn(BATTLE, 7, 0, "", "mem-7", "talon", "talon_wing",
                "Talon 7", 0, 0, List.of(), List.of(), List.of(), List.of(),
                0f, 0f, 0f, 0f, 0f, 300f, 300f, 0.7f, true, false, 0);
        FleetMemberAPI member = fakeMember();

        ShipAPI single = CoopLiveCombatClient.spawnSingleFighterCraft(fleet.proxy, fighter,
                new Vector2f(), spawn -> member);

        assertNotNull(single);
        assertEquals(1, fleet.memberCalls, "a fighter is one FleetMember of type SHIP");
        assertEquals(0, fleet.shipOrWingCalls,
                "and never spawnShipOrWing, which reads \"" + fighter.variantId()
                        + "\" as a whole wing");
    }

    @Test
    void aFighterThatCannotBeAMemberKeepsTheWingAndSaysSo() {
        FakeFleet fleet = new FakeFleet();
        ShipSpawn fighter = new ShipSpawn(BATTLE, 8, 0, "", "mem-8", "talon", "talon_wing",
                "Talon 8", 0, 0, List.of(), List.of(), List.of(), List.of(),
                0f, 0f, 0f, 0f, 0f, 300f, 300f, 0.7f, true, false, 0);

        LogCapture log = LogCapture.attach(CoopLiveCombatClient.class);
        ShipAPI hull;
        try {
            hull = CoopLiveCombatClient.spawnSingleFighterCraft(fleet.proxy, fighter,
                    new Vector2f(), spawn -> null);
        } finally {
            log.detach();
        }

        assertNotNull(hull, "the old wing path is still a fallback, not a dropped hull");
        assertEquals(0, fleet.memberCalls);
        assertEquals(1, fleet.shipOrWingCalls);
        assertEquals("talon_wing", fleet.lastVariantRequested);
        assertTrue(log.messages().stream().anyMatch(m -> m.contains("fighter netId=8")
                        && m.contains("single craft")),
                "the wing fallback is named in the log: " + log.messages());
    }

    // ---- fixtures -------------------------------------------------------------------------------

    private static CoopLiveCombatSession clientSession() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", SEAT, List.of()), "host");
        return session;
    }

    private static ShipSpawn station(int netId) {
        return new ShipSpawn(BATTLE, netId, 1, "", "enemy-station-" + netId,
                "station_orbital", "station_orbital_Std", "Orbital Station", 0, 0,
                List.of(), List.of(), List.of(), List.of(),
                0f, 0f, 0f, 0f, 0f, 9_000f, 9_000f, 0.8f, false, false, 0);
    }

    private static ShipSpawn module(int netId, int parentNetId, String hullId, String variantId) {
        return new ShipSpawn(BATTLE, netId, 1, "", "enemy-module-" + netId,
                hullId, variantId, "Module " + netId, 0, 0,
                List.of(), List.of(), List.of(), List.of(),
                0f, 0f, 0f, 0f, 0f, 1_500f, 1_500f, 0.8f, false, true, parentNetId);
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, ShipAPI> shipsByNetId(CoopLiveCombatClient client) throws Exception {
        Field f = CoopLiveCombatClient.class.getDeclaredField("shipsByNetId");
        f.setAccessible(true);
        return (Map<Integer, ShipAPI>) f.get(client);
    }

    private static FleetMemberAPI fakeMember() {
        return (FleetMemberAPI) Proxy.newProxyInstance(
                CoopModuleSpawnTest.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> "fighter-member";
                    case "toString" -> "fake-member";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static CombatEngineAPI engine(FakeFleet fleet) {
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CoopModuleSpawnTest.class.getClassLoader(),
                new Class<?>[]{CombatEngineAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleetManager" -> fleet.proxy;
                    case "getShips" -> new ArrayList<ShipAPI>();
                    case "getMapWidth" -> 18_000f;
                    case "getMapHeight" -> 16_000f;
                    case "isPaused" -> false;
                    case "isInCampaign" -> true;
                    case "toString" -> "engine";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    /** A fleet manager that hands out one hull per call and remembers which call was used. */
    private static final class FakeFleet implements InvocationHandler {
        final CombatFleetManagerAPI proxy;
        int shipOrWingCalls;
        int memberCalls;
        String lastVariantRequested = "";
        List<ShipAPI> stationChildren = List.of();

        FakeFleet() {
            proxy = (CombatFleetManagerAPI) Proxy.newProxyInstance(
                    CoopModuleSpawnTest.class.getClassLoader(),
                    new Class<?>[]{CombatFleetManagerAPI.class}, this);
        }

        @Override
        public Object invoke(Object self, Method method, Object[] args) {
            switch (method.getName()) {
                case "spawnShipOrWing" -> {
                    shipOrWingCalls++;
                    lastVariantRequested = (String) args[0];
                    FakeHull hull = new FakeHull(1, (String) args[0], (String) args[0]);
                    // A station deployed from its real variant carries its modules.
                    if ("station_orbital_Std".equals(lastVariantRequested)) {
                        hull.children = stationChildren;
                    }
                    return hull.proxy;
                }
                case "spawnFleetMember" -> {
                    memberCalls++;
                    return new FakeHull(1, "fighter", "talon_wing").proxy;
                }
                case "toString" -> {
                    return "fake-fleet";
                }
                case "hashCode" -> {
                    return System.identityHashCode(self);
                }
                case "equals" -> {
                    return self == args[0];
                }
                default -> {
                    return defaultValue(method.getReturnType());
                }
            }
        }
    }

    /** The minimum a hull has to answer while it is being configured and matched. */
    private static final class FakeHull implements InvocationHandler {
        final ShipAPI proxy;
        final int owner;
        final String hullId;
        final String variantId;
        final Vector2f loc = new Vector2f();
        final Vector2f vel = new Vector2f();
        List<ShipAPI> children = List.of();
        float hp;

        FakeHull(int owner, String hullId, String variantId) {
            this.owner = owner;
            this.hullId = hullId;
            this.variantId = variantId;
            this.proxy = (ShipAPI) Proxy.newProxyInstance(
                    CoopModuleSpawnTest.class.getClassLoader(),
                    new Class<?>[]{ShipAPI.class}, this);
        }

        @Override
        public Object invoke(Object self, Method method, Object[] args) {
            switch (method.getName()) {
                case "getLocation" -> {
                    return loc;
                }
                case "getVelocity" -> {
                    return vel;
                }
                case "getFacing" -> {
                    return 0f;
                }
                case "setFacing" -> {
                    return null;
                }
                case "getAngularVelocity" -> {
                    return 0f;
                }
                case "setAngularVelocity" -> {
                    return null;
                }
                case "isAlive" -> {
                    return true;
                }
                case "isHulk" -> {
                    return false;
                }
                case "isFighter" -> {
                    return false;
                }
                case "isStationModule" -> {
                    return false;
                }
                case "getOwner" -> {
                    return owner;
                }
                case "getHullSpec" -> {
                    return hullSpec(hullId);
                }
                case "getVariant" -> {
                    return variant(variantId);
                }
                case "getChildModulesCopy" -> {
                    return new ArrayList<>(children);
                }
                case "setParentStation" -> {
                    return null;
                }
                case "setStationSlot" -> {
                    return null;
                }
                case "getHitpoints" -> {
                    return hp;
                }
                case "getMaxHitpoints" -> {
                    return 1_500f;
                }
                case "setHitpoints" -> {
                    hp = (Float) args[0];
                    return null;
                }
                case "getCollisionRadius" -> {
                    return 60f;
                }
                case "getMutableStats" -> {
                    return null;
                }
                case "getShield", "getFluxTracker", "getSystem", "getPhaseCloak",
                        "getArmorGrid", "getAllWeapons", "getWeaponGroupsCopy" -> {
                    return null;
                }
                case "toString" -> {
                    return "fake-hull:" + hullId;
                }
                case "hashCode" -> {
                    return System.identityHashCode(self);
                }
                case "equals" -> {
                    return self == args[0];
                }
                default -> {
                    return defaultValue(method.getReturnType());
                }
            }
        }
    }

    private static ShipHullSpecAPI hullSpec(String hullId) {
        return (ShipHullSpecAPI) Proxy.newProxyInstance(
                CoopModuleSpawnTest.class.getClassLoader(),
                new Class<?>[]{ShipHullSpecAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getHullId" -> hullId;
                    case "getAllWeaponSlotsCopy" -> List.of();
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static ShipVariantAPI variant(String variantId) {
        return (ShipVariantAPI) Proxy.newProxyInstance(
                CoopModuleSpawnTest.class.getClassLoader(),
                new Class<?>[]{ShipVariantAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getHullVariantId" -> variantId;
                    case "getStationModules" -> java.util.Map.of();
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static final class RecordingTransport implements CoopLiveCombatAuthority.Transport {
        @Override
        public void sendTcp(CoopMessages.Type type, String body) {
        }

        @Override
        public void sendUdp(CoopMessages.Type type, String body, long nowMillis) {
        }
    }
}
