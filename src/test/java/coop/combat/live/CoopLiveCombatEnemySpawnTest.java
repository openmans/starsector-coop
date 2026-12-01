package coop.combat.live;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.combat.live.CoopCombatNetCodec.CombatEvent;
import coop.combat.live.CoopCombatNetCodec.CombatInit;
import coop.combat.live.CoopCombatNetCodec.ShipSpawn;
import coop.combat.live.CoopCombatNetCodec.ShipStateBatch;
import coop.combat.live.CoopCombatNetCodec.ShipStateSample;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The enemy-hull half of the live arena: a streamed enemy {@code COMBAT_SPAWN} whose creation the
 * engine refuses at first must still end up in the arena, moving, instead of costing that hull the
 * whole battle.
 *
 * <p>This is the 0.4.5 report stated plainly - "my partner's enemies never sync, they are missing or
 * stand in one place". A spawn frame is sent once and the old creation path returned silently on a
 * null member / null from the engine, so a refused enemy hull was simply absent, forever, with
 * nothing in the log. The ledger keeps the frame and the retry builds it; the state stream then
 * drives it exactly like an own hull.
 */
class CoopLiveCombatEnemySpawnTest {

    private static final String BATTLE = "battle-enemy";
    private static final int SEAT = 5;

    @Test
    void anEnemySpawnTheEngineRefusesIsBuiltByTheRetry() throws Exception {
        CoopLiveCombatSession session = clientSession();
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, wire, "Alex");

        FakeFleet fleet = new FakeFleet();
        fleet.refusalsLeft = 1; // the first creation of this hull is refused
        CombatEngineAPI engine = engine(fleet);

        session.enqueueSpawn(enemySpawn(21, 900f, 400f));
        LogCapture log = LogCapture.attach(CoopLiveCombatClient.class);
        try {
            // Frame 1: the frame arrives, the engine refuses, the hull stays missing (for now).
            client.onFrame(engine, 1f / 60f, List.of(), 1_000L);
            assertNull(shipsByNetId(client).get(21), "the refused hull is not in the arena yet");
            assertEquals(1, fleet.creationAttempts, "one attempt was made");

            // Frame 2, 100 ms later: still inside the first backoff, so no second engine call.
            client.onFrame(engine, 1f / 60f, List.of(), 1_100L);
            assertEquals(1, fleet.creationAttempts, "the retry waits out its delay");

            // Frame 3, past the 250 ms backoff: the retry builds the enemy hull.
            client.onFrame(engine, 1f / 60f, List.of(), 1_400L);
        } finally {
            log.detach();
        }

        ShipAPI enemy = shipsByNetId(client).get(21);
        assertNotNull(enemy, "the enemy hull must exist in the arena after the retry");
        assertEquals(2, fleet.creationAttempts, "exactly one retry was needed");
        assertTrue(log.messages().stream().anyMatch(m -> m.contains("could not create ship netId=21")
                        && m.contains("owner=1")),
                "the first failure is named with its owner: " + log.messages());
        assertTrue(log.messages().stream().anyMatch(m -> m.contains("the retry created ship")
                        && m.contains("netId=21")),
                "and the successful retry says so: " + log.messages());
        assertEquals(900f, enemy.getLocation().x, 0.01f,
                "the hull is placed where the spawn frame said, not at the map origin");
        assertEquals(400f, enemy.getLocation().y, 0.01f);
        assertEquals(1, fleet.lastSideUsed,
                "an owner=1 hull is asked of fleet manager 1, i.e. the enemy side");
    }

    @Test
    void aReplayedFrameForAHullAlreadyInTheArenaIsNotBuiltTwice() throws Exception {
        CoopLiveCombatSession session = clientSession();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, new RecordingTransport(), "Alex");

        FakeFleet fleet = new FakeFleet();
        CombatEngineAPI engine = engine(fleet);

        session.enqueueSpawn(enemySpawn(22, 0f, 0f));
        client.onFrame(engine, 1f / 60f, List.of(), 1_000L);
        ShipAPI first = shipsByNetId(client).get(22);
        assertNotNull(first);

        session.enqueueSpawn(enemySpawn(22, 500f, 500f));
        client.onFrame(engine, 1f / 60f, List.of(), 1_050L);

        assertEquals(first, shipsByNetId(client).get(22), "the live puppet is not replaced");
        assertEquals(1, fleet.creationAttempts, "and the engine was not asked a second time");
        assertEquals(1, shipsByNetId(client).size());
    }

    @Test
    void anEnemyHullThatNeverBuildsKeepsBeingRetriedAtTheCappedRate() throws Exception {
        CoopLiveCombatSession session = clientSession();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, new RecordingTransport(), "Alex");

        FakeFleet fleet = new FakeFleet();
        fleet.refusalsLeft = Integer.MAX_VALUE;
        CombatEngineAPI engine = engine(fleet);

        session.enqueueSpawn(enemySpawn(41, 0f, 0f));
        for (long now = 1_000L; now <= 9_000L; now += 100L) {
            client.onFrame(engine, 1f / 60f, List.of(), now);
        }

        assertNull(shipsByNetId(client).get(41));
        // 250 + 500 + 1000 + 2000 + 2000 + 2000 fits in 8 s; 80 frames at 100 ms would be 80 calls
        // if the backoff were ignored.
        assertTrue(fleet.creationAttempts >= 4 && fleet.creationAttempts <= 7,
                "a hull that cannot be built is retried slowly, not every frame: "
                        + fleet.creationAttempts);
    }

    @Test
    void aDeadEnemyHullIsNotRebuiltByAReplay() throws Exception {
        CoopLiveCombatSession session = clientSession();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, new RecordingTransport(), "Alex");

        FakeFleet fleet = new FakeFleet();
        CombatEngineAPI engine = engine(fleet);

        session.enqueueSpawn(enemySpawn(51, 0f, 0f));
        client.onFrame(engine, 1f / 60f, List.of(), 1_000L);
        assertNotNull(shipsByNetId(client).get(51));

        // The authority says it left the battle, then re-announces every hull (a resync we asked for).
        session.enqueueEvent(new CombatEvent(BATTLE, CoopCombatNetCodec.EVT_SHIP_RETREATED,
                51, 0, 0f, 0f, 0f, 0f, 0f, ""), "");
        client.onFrame(engine, 1f / 60f, List.of(), 1_100L);
        assertNull(shipsByNetId(client).get(51), "the gone puppet left the arena");

        session.enqueueSpawn(enemySpawn(51, 0f, 0f));
        int attemptsBefore = fleet.creationAttempts;
        client.onFrame(engine, 1f / 60f, List.of(), 1_150L);

        assertEquals(attemptsBefore, fleet.creationAttempts,
                "a replayed frame for a hull the battle already lost must not build it again");
        assertNull(shipsByNetId(client).get(51));
    }

    @Test
    void aPuppetTheAuthorityStoppedStreamingIsDroppedInsteadOfLeftFrozen() throws Exception {
        CoopLiveCombatSession session = clientSession();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, new RecordingTransport(), "Alex");

        FakeFleet fleet = new FakeFleet();
        CombatEngineAPI engine = engine(fleet);

        session.enqueueSpawn(enemySpawn(61, 0f, 0f));
        client.onFrame(engine, 1f / 60f, List.of(), 1_000L);
        assertNotNull(shipsByNetId(client).get(61));

        // The stream stays alive (samples for another hull keep arriving) but hull 61 never appears in
        // it again: the authority's copy left the engine and its removal event was lost.
        for (long now = 6_000L; now <= 12_000L; now += 500L) {
            session.enqueueState(new ShipStateBatch(BATTLE, (int) (now / 500L),
                    List.of(stateSample(62))));
            client.onFrame(engine, 1f / 60f, List.of(), now);
        }

        assertNull(shipsByNetId(client).get(61),
                "a hull the authority no longer streams must not stand frozen in the arena");
        assertTrue(CoopLiveCombatClient.isStalePuppet(1_000L, 7_000L, 100L),
                "six seconds of silence on a healthy stream is stale");
        assertFalse(CoopLiveCombatClient.isStalePuppet(1_000L, 4_000L, 100L),
                "three seconds of silence is a hitch, not a dead hull");
        assertFalse(CoopLiveCombatClient.isStalePuppet(1_000L, 9_000L, -1L),
                "with no stream at all every hull is silent: nothing may be reaped");
        assertFalse(CoopLiveCombatClient.isStalePuppet(1_000L, 9_000L, 5_000L),
                "a stalled stream silences every hull; that is not the same as a dead enemy");
    }

    @Test
    void stateSamplesAreCountedAgainstTheOwnerTheSpawnDeclared() throws Exception {
        CoopLiveCombatSession session = clientSession();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, new RecordingTransport(), "Alex");

        FakeFleet fleet = new FakeFleet();
        CombatEngineAPI engine = engine(fleet);

        session.enqueueSpawn(enemySpawn(71, 0f, 0f));
        client.onFrame(engine, 1f / 60f, List.of(), 1_000L);
        session.enqueueState(new ShipStateBatch(BATTLE, 1, List.of(stateSample(71))));
        client.onFrame(engine, 1f / 60f, List.of(), 1_100L);

        CoopSpawnLedger ledger = ledger(client);
        assertEquals(1, ledger.created());
        assertTrue(ledger.healthLine().contains("1=enemy:"),
                "an enemy hull is booked as the enemy's: " + ledger.healthLine());
        assertTrue(ledger.healthLine().contains("states byOwner={1=enemy:1}"),
                "and its sample too: " + ledger.healthLine());
    }

    // ---- fixtures --------------------------------------------------------------------------------

    private static CoopLiveCombatSession clientSession() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", SEAT, List.of()), "host");
        return session;
    }

    private static ShipSpawn enemySpawn(int netId, float x, float y) {
        return new ShipSpawn(BATTLE, netId, 1, "", "enemy-mem-" + netId,
                "kite", "kite_default_D", "Pirate Kite " + netId, 8, 8,
                List.of(), List.of(), List.of(), List.of(),
                x, y, 90f, 0f, 0f, 2_000f, 2_400f, 0.6f, false, false, 0);
    }

    private static ShipStateSample stateSample(int netId) {
        return new ShipStateSample(netId, 10f, 20f, 0f, 0f, 0f, 0f, 2_000f, 2_400f, 0.6f,
                0f, 0f, 0f, 0, 0f, 0f, 0, 0f, 0, 0f,
                new int[0], new int[0], 0, 0);
    }

    @SuppressWarnings("unchecked")
    private static CoopSpawnLedger ledger(CoopLiveCombatClient client) throws Exception {
        Field f = CoopLiveCombatClient.class.getDeclaredField("spawns");
        f.setAccessible(true);
        return (CoopSpawnLedger) f.get(client);
    }

    /** A fleet manager that refuses the first N creations, then accepts. */
    private static final class FakeFleet implements InvocationHandler {
        final CombatFleetManagerAPI proxy;
        int refusalsLeft;
        int creationAttempts;
        /** The side the client asked for last: 1 for an enemy hull, 0 for an own one. */
        int lastSideUsed = -1;

        FakeFleet() {
            proxy = (CombatFleetManagerAPI) Proxy.newProxyInstance(
                    CoopLiveCombatEnemySpawnTest.class.getClassLoader(),
                    new Class<?>[]{CombatFleetManagerAPI.class}, this);
        }

        @Override
        public Object invoke(Object self, Method method, Object[] args) {
            switch (method.getName()) {
                case "spawnShipOrWing" -> {
                    // The path this client actually takes: a projected FleetMember needs
                    // Global.getSettings(), which a unit test has no engine for, so the variant
                    // route is the one under test here.
                    creationAttempts++;
                    if (refusalsLeft > 0) {
                        refusalsLeft--;
                        return null;
                    }
                    return new FakeHull(lastSideUsed).proxy;
                }
                case "spawnFleetMember", "setSuppressDeploymentMessages" -> {
                    return null;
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

    /** The minimum a puppet has to answer while it is being configured. */
    private static final class FakeHull implements InvocationHandler {
        final ShipAPI proxy;
        final int owner;
        final Vector2f loc = new Vector2f();
        final Vector2f vel = new Vector2f();
        float facing;
        float hp;
        boolean alive = true;

        FakeHull(int owner) {
            this.owner = owner;
            proxy = (ShipAPI) Proxy.newProxyInstance(
                    CoopLiveCombatEnemySpawnTest.class.getClassLoader(),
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
                    return facing;
                }
                case "setFacing" -> {
                    facing = (Float) args[0];
                    return null;
                }
                case "getAngularVelocity" -> {
                    return 0f;
                }
                case "setAngularVelocity" -> {
                    return null;
                }
                case "isAlive" -> {
                    return alive;
                }
                case "isHulk" -> {
                    return false;
                }
                case "isFighter" -> {
                    return false;
                }
                case "getOwner" -> {
                    return owner;
                }
                case "getHitpoints" -> {
                    return hp;
                }
                case "getMaxHitpoints" -> {
                    return 2_400f;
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
                    return "fake-hull";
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

    private static CombatEngineAPI engine(FakeFleet fleet) {
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CoopLiveCombatEnemySpawnTest.class.getClassLoader(),
                new Class<?>[]{CombatEngineAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleetManager" -> {
                        fleet.lastSideUsed = (Integer) args[0];
                        yield fleet.proxy;
                    }
                    case "getShips" -> new ArrayList<ShipAPI>();
                    case "getMapWidth" -> 18_000f;
                    case "getMapHeight" -> 16_000f;
                    case "isPaused" -> false;
                    case "isInCampaign" -> true;
                    case "getPlayerShip" -> null;
                    case "getViewport" -> null;
                    case "toString" -> "engine";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, ShipAPI> shipsByNetId(CoopLiveCombatClient client) throws Exception {
        Field f = CoopLiveCombatClient.class.getDeclaredField("shipsByNetId");
        f.setAccessible(true);
        return (Map<Integer, ShipAPI>) f.get(client);
    }

    private static final class RecordingTransport implements CoopLiveCombatAuthority.Transport {
        final List<String> frames = new ArrayList<>();

        @Override
        public void sendTcp(CoopMessages.Type type, String body) {
            frames.add(type + "|" + body);
        }

        @Override
        public void sendUdp(CoopMessages.Type type, String body, long nowMillis) {
        }
    }
}
