package coop.combat.live;

import com.fs.starfarer.api.combat.CombatEngineAPI;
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
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The seat-upgrade resync, both ends of it.
 *
 * <p>The authority's second {@code COMBAT_INIT} for a battle (the first one went out before it had a
 * hull of ours, so it carried seat 0) used to wipe every {@code COMBAT_SPAWN} the client had already
 * buffered. A spawn is announced exactly once, so those hulls - 13 of 35 in the reported fight, the
 * pilot's own among them - never appeared in the arena while the authority's side looked alive.
 *
 * <p>Three rules are pinned here: a repeat INIT of the same battle keeps the buffers and only moves
 * the seat, an INIT for a different battle clears them, and the authority replays every spawn it
 * knows once a client is seated late (the client drops a netId it already has, so the replay is
 * harmless to a client that was never behind).
 */
class CoopLiveCombatResyncTest {

    private static final String BATTLE = "c69117fe";

    // ---- session: a repeat INIT of the same battle keeps what was buffered ----------------------

    @Test
    void aRepeatInitOfTheSameBattleKeepsTheSpawnsItAlreadyBuffered() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 0, List.of()), "host");
        assertFalse(session.isClientArenaActive(), "seat 0 holds the arena until a seat exists");

        // The battle streams while the client waits for its seat: two ships, an armour/state tick and
        // a pause event. This is the traffic that used to be thrown away.
        session.enqueueSpawn(spawn(BATTLE, 5, "mem-pilot"));
        session.enqueueSpawn(spawn(BATTLE, 14, "mem-wing"));
        session.enqueueState(new ShipStateBatch(BATTLE, 7, List.of()));
        session.enqueueEvent(pauseEvent(BATTLE, true));

        // The seat-upgrade INIT: same battle, now with the netId of the hull the authority found.
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 5, List.of()), "host");

        assertEquals(5, session.pilotedShipNetId(), "the seat became known");
        assertTrue(session.isClientArenaActive(), "the seated arena must launch");
        CombatInit launch = session.consumePendingClientLaunch();
        assertNotNull(launch);
        assertEquals(5, launch.initialPilotNetId(), "the arena opens with the upgraded INIT");

        assertEquals(5, session.pollSpawn().netId(), "the seat's own ship survived the second INIT");
        assertEquals(14, session.pollSpawn().netId(), "so did every other buffered hull");
        assertNull(session.pollSpawn());
        assertEquals(7, session.pollState().tickSeq(), "buffered state batches survived too");
        assertNotNull(session.pollClientEvent(), "and the buffered events");
    }

    @Test
    void anInitForANewBattleStillClearsTheBuffers() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 1, List.of()), "host");
        session.enqueueSpawn(spawn(BATTLE, 5, "mem-pilot"));
        session.enqueueState(new ShipStateBatch(BATTLE, 7, List.of()));
        session.enqueueEvent(pauseEvent(BATTLE, true));

        session.acceptClientInit(
                new CombatInit("battle-next", 18_000f, 16_000f, "Host", "guest-1", 2, List.of()), "host");

        assertNull(session.pollSpawn(), "a new battle must not inherit the old one's ships");
        assertNull(session.pollState(), "nor its state stream");
        assertNull(session.pollClientEvent(), "nor its events");
        assertEquals(2, session.pilotedShipNetId());
        assertEquals("battle-next", session.battleId());
    }

    @Test
    void isSameBattleInitAnswersOnlyForTheBattleAlreadyRunning() {
        assertTrue(CoopLiveCombatSession.isSameBattleInit(BATTLE, BATTLE));
        assertTrue(CoopLiveCombatSession.isSameBattleInit(BATTLE, " " + BATTLE + " "),
                "a padded id from the wire is the same battle");
        assertFalse(CoopLiveCombatSession.isSameBattleInit(BATTLE, "battle-next"),
                "a different id is a different battle");
        assertFalse(CoopLiveCombatSession.isSameBattleInit("", BATTLE),
                "a session that knows no battle has not seen this one");
        assertFalse(CoopLiveCombatSession.isSameBattleInit(null, BATTLE));
        assertFalse(CoopLiveCombatSession.isSameBattleInit(BATTLE, null));
        assertFalse(CoopLiveCombatSession.isSameBattleInit("", ""));
    }

    @Test
    void aRepeatSeatlessInitCannotTakeBackTheSeatWeAlreadyFly() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 5, List.of()), "host");
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 0, List.of()), "host");

        assertEquals(5, session.pilotedShipNetId(), "only a real seat moves the seat");
        assertTrue(session.isClientArenaActive(), "the arena stays armed");
        assertFalse(session.isWaitingForSeat(), "there is nothing left to wait for");
    }

    @Test
    void aRepeatInitCannotRearmArenaThatIsAlreadyRunningOrUndoAPause() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 5, List.of()), "host");
        assertNotNull(session.consumePendingClientLaunch(), "the arena opened");
        session.setRemotePaused(true, "Alice");

        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 6, List.of()), "host");

        assertNull(session.consumePendingClientLaunch(),
                "a repeat INIT must not start a second arena on top of the live one");
        assertTrue(session.isClientArenaActive(), "the running arena is still the client's");
        assertEquals(6, session.pilotedShipNetId(), "the new seat is taken");
        assertTrue(session.isRemotePaused(), "a repeat INIT is not a new battle: the pause stands");
        assertEquals("Alice", session.pausedByName());
    }

    // ---- authority: a late INIT is followed by every spawn this battle already sent -------------

    @Test
    void aLateInitIsFollowedByEverySpawnTheBattleAlreadyKnows() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = new CoopLiveCombatAuthority(session, wire, () -> 0L, "Host");

        // Frame 1: no hull of the guest's in the engine, so its INIT carries seat 0 and is held.
        authority.onFrame(engineOf(List.of()), Set.of("mem-p"), 1_000L);
        // Frame 2: two other hulls spawn. They are broadcast, and still no seat exists. The engine
        // keeps the same objects frame to frame, so the proxies are reused here too.
        ShipAPI hullA = ship("mem-a");
        ShipAPI hullB = ship("mem-b");
        authority.onFrame(engineOf(List.of(hullA, hullB)), Set.of("mem-p"), 1_100L);
        assertEquals(2, wire.of(CoopMessages.Type.COMBAT_SPAWN).size(),
                "the two early hulls were announced once, before any seat existed");

        // Frame 3: the guest's own hull is deployed. The late INIT goes out and the replay follows.
        LogCapture log = LogCapture.attach(CoopLiveCombatAuthority.class);
        try {
            authority.onFrame(engineOf(List.of(hullA, hullB, ship("mem-p"))),
                    Set.of("mem-p"), 1_200L);
        } finally {
            log.detach();
        }

        List<RecordingTransport.Frame> inits = wire.of(CoopMessages.Type.COMBAT_INIT);
        assertEquals(2, inits.size(), "a seat-less INIT does not retire the client");
        assertEquals(3, CoopCombatNetCodec.decodeInit(inits.get(1).body()).initialPilotNetId(),
                "the late INIT names the guest's hull");

        List<Integer> spawnNetIds = new ArrayList<>();
        for (RecordingTransport.Frame frame : wire.of(CoopMessages.Type.COMBAT_SPAWN)) {
            spawnNetIds.add(CoopCombatNetCodec.decodeSpawn(frame.body()).netId());
        }
        assertEquals(List.of(1, 2, 3, 1, 2, 3), spawnNetIds,
                "after the late INIT every known spawn is replayed: the two older hulls and the seat's");
        List<String> replayed = log.messages().stream()
                .filter(m -> m.contains("re-sent 3 COMBAT_SPAWN")).toList();
        assertEquals(1, replayed.size(), "one INFO line says how many frames were replayed: "
                + log.messages());
        assertTrue(replayed.get(0).contains("guest-1"), replayed.get(0));
    }

    @Test
    void eachLateClientGetsItsOwnCatchUpOfTheSameSpawns() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        session.addClient("guest-2");
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = new CoopLiveCombatAuthority(session, wire, () -> 0L, "Host");

        Map<String, Set<String>> owned = new LinkedHashMap<>();
        owned.put("guest-1", Set.of("mem-a"));
        owned.put("guest-2", Set.of("mem-b"));

        authority.onFrame(engineOf(List.of()), owned, 1_000L);
        authority.onFrame(engineOf(List.of(ship("mem-a"), ship("mem-b"))), owned, 1_100L);

        long spawnsToGuest1 = wire.of(CoopMessages.Type.COMBAT_SPAWN).stream()
                .filter(f -> "guest-1".equals(f.recipient())).count();
        long spawnsToGuest2 = wire.of(CoopMessages.Type.COMBAT_SPAWN).stream()
                .filter(f -> "guest-2".equals(f.recipient())).count();
        assertEquals(2, spawnsToGuest1, "guest-1 is caught up with both hulls: "
                + wire.of(CoopMessages.Type.COMBAT_SPAWN));
        assertEquals(2, spawnsToGuest2, "and so is guest-2, on its own lane");
        assertEquals(2, wire.of(CoopMessages.Type.COMBAT_SPAWN).stream()
                        .filter(f -> f.recipient().isEmpty()).count(),
                "the two new hulls were still broadcast to everybody");
    }

    // ---- client: a replayed spawn never doubles or replaces a live puppet -----------------------

    @Test
    void aReplayedSpawnForAnAlreadyKnownNetIdLeavesTheEngineAlone() throws Exception {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 5, List.of()), "host");

        CoopLiveCombatClient client = new CoopLiveCombatClient(session, new NoopTransport(), "Alex");
        ShipAPI live = ship("mem-pilot");
        shipsByNetId(client).put(5, live);

        List<String> engineCalls = new ArrayList<>();
        CombatEngineAPI engine = engineProxy(engineCalls);

        ShipSpawn replay = spawn(BATTLE, 5, "mem-pilot");
        spawnShipFromNet(client, engine, replay);
        spawnShipFromNet(client, engine, replay);

        assertTrue(engineCalls.isEmpty(),
                "a netId the client already has must return before the engine is touched: " + engineCalls);
        assertSame(live, shipsByNetId(client).get(5), "the live puppet is not replaced");
        assertEquals(1, shipsByNetId(client).size());
    }

    // ---- client: the no-seat diagnostic names the seat it actually holds -----------------------

    @Test
    void theNoSeatLinePrintsTheRealSeatInsteadOfTheFirstInitsZero() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 42, List.of()), "host");
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, new NoopTransport(), "Alex");

        LogCapture log = LogCapture.attach(CoopLiveCombatClient.class);
        try {
            client.onFrame(engineOf(List.of()), 1f / 60f, List.of(), 1_000L);
        } finally {
            log.detach();
        }

        List<String> lines = log.messages().stream()
                .filter(m -> m.contains("observer - no seat")).toList();
        assertEquals(1, lines.size(), "one line per arena: " + log.messages());
        assertTrue(lines.get(0).contains("seat=42"), lines.get(0));
        assertFalse(lines.get(0).contains("initialPilotNetId=0"),
                "the seat is known here; the line must not claim it was zero: " + lines.get(0));
    }

    // ---- a lost spawn frame: the client asks, the authority replays ----------------------------------

    @Test
    void shipStatesForAHullWithNoSpawnFrameMakeTheClientAskForAReplay() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 5, List.of()), "host");
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, wire, "Alex");

        // Hull 42 is fighting on the authority's side - its state samples arrive - but its
        // COMBAT_SPAWN never reached this arena, so no puppet exists for it.
        session.enqueueState(new ShipStateBatch(BATTLE, 1, List.of(sample(42, 1))));
        client.onFrame(engineOf(List.of()), 1f / 60f, List.of(), 1_000L);
        client.onFrame(engineOf(List.of()), 1f / 60f, List.of(), 1_040L);

        List<RecordingTransport.Frame> events = wire.of(CoopMessages.Type.COMBAT_EVENT);
        assertEquals(1, events.size(), "one request, not one per sample: " + events);
        CombatEvent ask = CoopCombatNetCodec.decodeEvent(events.get(0).body());
        assertEquals(CoopCombatNetCodec.EVT_SPAWN_RESYNC, ask.kind());
        assertTrue(ask.text().contains("42"), "the request names the missing hull: " + ask.text());
        assertEquals(BATTLE, ask.battleId());
    }

    @Test
    void aSecondReplayRequestWaitsOutTheCoolDown() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 5, List.of()), "host");
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, wire, "Alex");

        session.enqueueState(new ShipStateBatch(BATTLE, 1, List.of(sample(42, 1), sample(43, 1))));
        client.onFrame(engineOf(List.of()), 1f / 60f, List.of(), 1_000L);
        for (long now = 1_040L; now <= 1_200L; now += 20L) {
            client.onFrame(engineOf(List.of()), 1f / 60f, List.of(), now);
        }

        assertEquals(1, wire.of(CoopMessages.Type.COMBAT_EVENT).size(),
                "a client that keeps seeing states for a hull it cannot get must not flood the link");
    }

    @Test
    void aClientWhichAsksForASpawnReplayGetsEveryHullOfTheBattleAgain() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = new CoopLiveCombatAuthority(session, wire, () -> 0L, "Host");

        ShipAPI own = ship("mem-a");
        ShipAPI enemy = shipOwner("mem-e", 1);
        authority.onFrame(engineOf(List.of(own, enemy)), Set.of("mem-a"), 1_000L);
        assertEquals(2, wire.of(CoopMessages.Type.COMBAT_SPAWN).size(), "the two hulls were announced");

        LogCapture log = LogCapture.attach(CoopLiveCombatAuthority.class);
        try {
            session.enqueueEvent(new CombatEvent(BATTLE, CoopCombatNetCodec.EVT_SPAWN_RESYNC,
                    0, 0, 0f, 0f, 0f, 0f, 0f, "2"), "guest-1");
            authority.onFrame(engineOf(List.of(own, enemy)), Set.of("mem-a"), 1_100L);
        } finally {
            log.detach();
        }

        List<Integer> netIds = new ArrayList<>();
        for (RecordingTransport.Frame frame : wire.of(CoopMessages.Type.COMBAT_SPAWN)) {
            netIds.add(CoopCombatNetCodec.decodeSpawn(frame.body()).netId());
        }
        assertEquals(List.of(1, 2, 1, 2), netIds,
                "every hull of the battle is re-announced, the enemy's included");
        assertTrue(log.messages().stream().anyMatch(m -> m.contains("re-sent 2 COMBAT_SPAWN")),
                "the replay says how many frames went out: " + log.messages());
        assertTrue(log.messages().stream().anyMatch(m -> m.contains("on a spawn-sync request")),
                "and why they did: " + log.messages());
    }

    @Test
    void aSpawnResyncRequestFromANonClientIsRefused() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        session.addClient("guest-2");
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = new CoopLiveCombatAuthority(session, wire, () -> 0L, "Host");

        ShipAPI own = ship("mem-a");
        authority.onFrame(engineOf(List.of(own)), Set.of("mem-a"), 1_000L);
        int before = wire.of(CoopMessages.Type.COMBAT_SPAWN).size();

        session.enqueueEvent(new CombatEvent(BATTLE, CoopCombatNetCodec.EVT_SPAWN_RESYNC,
                0, 0, 0f, 0f, 0f, 0f, 0f, "9", "stranger"), "stranger");
        authority.onFrame(engineOf(List.of(own)), Set.of("mem-a"), 1_100L);

        assertEquals(before, wire.of(CoopMessages.Type.COMBAT_SPAWN).size(),
                "a peer that does not fly in this battle cannot make the authority re-send anything");
    }

    @Test
    void theSpawnResyncKindSurvivesTheWire() {
        CombatEvent ask = new CombatEvent(BATTLE, CoopCombatNetCodec.EVT_SPAWN_RESYNC,
                0, 0, 0f, 0f, 0f, 0f, 0f, "12,13");
        CombatEvent back = CoopCombatNetCodec.decodeEvent(CoopCombatNetCodec.encodeEvent(ask));

        assertEquals(CoopCombatNetCodec.EVT_SPAWN_RESYNC, back.kind());
        assertEquals("12,13", back.text());
        assertEquals(BATTLE, back.battleId());
    }

    // ---- fixtures --------------------------------------------------------------------------------

    private static ShipStateSample sample(int netId, int turrets) {
        return new ShipStateSample(netId, 100f, 200f, 0f, 0f, 0f, 0f, 1_000f, 1_200f, 0.7f,
                0f, 0f, 0f, 0, 0f, 0f, 0, 0f, 0, 0f,
                new int[turrets], new int[turrets], 0, 0);
    }

    private static ShipSpawn spawn(String battleId, int netId, String memberId) {
        return new ShipSpawn(battleId, netId, 0, "guest-1", memberId,
                "hammerhead", "hammerhead_Elite", "ISS " + memberId, 10, 10,
                List.of(), List.of(), List.of(), List.of(),
                100f, 200f, 0f, 0f, 0f, 5_000f, 6_000f, 0.7f, false, false, 0);
    }

    private static CombatEvent pauseEvent(String battleId, boolean paused) {
        return new CombatEvent(battleId, CoopCombatNetCodec.EVT_PAUSE, paused ? 1 : 0, 0,
                0f, 0f, 0f, 0f, 0f, "Alice");
    }

    /** A hull answering both the direct member id and the member object (the deployed shape). */
    private static ShipAPI ship(String memberId) {
        return shipOwner(memberId, 0);
    }

    /** The same, for an enemy hull: the owner is what the spawn frame declares and the client books. */
    private static ShipAPI shipOwner(String memberId, int owner) {
        FleetMemberAPI member = (FleetMemberAPI) Proxy.newProxyInstance(
                CoopLiveCombatResyncTest.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> memberId;
                    case "toString" -> "member:" + memberId;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        return (ShipAPI) Proxy.newProxyInstance(
                CoopLiveCombatResyncTest.class.getClassLoader(),
                new Class<?>[]{ShipAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleetMemberId" -> memberId;
                    case "getFleetMember" -> member;
                    case "getOwner" -> owner;
                    case "isFighter" -> false;
                    case "isStationModule" -> false;
                    case "isAlive" -> true;
                    case "isHulk" -> false;
                    case "isRetreating" -> false;
                    case "getHitpoints", "getMaxHitpoints" -> 3_000f;
                    case "getCurrentCR" -> 0.7f;
                    case "getName" -> "ISS " + memberId;
                    case "getVariant" -> null;
                    case "getHullSpec" -> null;
                    case "getLocation" -> new Vector2f(0f, 0f);
                    case "getVelocity" -> new Vector2f(0f, 0f);
                    case "getFacing" -> 0f;
                    case "toString" -> "ship:" + memberId;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    /** The engine surface both halves walk, with no arena behind it. */
    private static CombatEngineAPI engineOf(List<ShipAPI> ships) {
        List<ShipAPI> mutable = new ArrayList<>(ships);
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CoopLiveCombatResyncTest.class.getClassLoader(),
                new Class<?>[]{CombatEngineAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getShips" -> mutable;
                    case "getMapWidth" -> 18_000f;
                    case "getMapHeight" -> 16_000f;
                    case "isPaused" -> false;
                    case "isInCampaign" -> true;
                    case "getPlayerShip" -> null;
                    case "getFleetManager" -> null;
                    case "toString" -> "engine";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    /** Records every call, so "the engine was never touched" is an assertion, not a hope. */
    private static CombatEngineAPI engineProxy(List<String> calls) {
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CoopLiveCombatResyncTest.class.getClassLoader(),
                new Class<?>[]{CombatEngineAPI.class},
                (self, method, args) -> {
                    calls.add(method.getName());
                    return defaultValue(method.getReturnType());
                });
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, ShipAPI> shipsByNetId(CoopLiveCombatClient client) throws Exception {
        Field f = CoopLiveCombatClient.class.getDeclaredField("shipsByNetId");
        f.setAccessible(true);
        return (Map<Integer, ShipAPI>) f.get(client);
    }

    private static void spawnShipFromNet(CoopLiveCombatClient client, CombatEngineAPI engine,
                                         ShipSpawn spawn) throws Exception {
        Method m = CoopLiveCombatClient.class.getDeclaredMethod(
                "spawnShipFromNet", CombatEngineAPI.class, ShipSpawn.class, long.class);
        m.setAccessible(true);
        m.invoke(client, engine, spawn, System.currentTimeMillis());
    }

    private static final class RecordingTransport implements CoopLiveCombatAuthority.Transport {
        record Frame(CoopMessages.Type type, String body, String recipient) {
        }

        final List<Frame> frames = new ArrayList<>();

        @Override
        public void sendTcp(CoopMessages.Type type, String body) {
            frames.add(new Frame(type, body, ""));
        }

        @Override
        public void sendTcp(String peerId, CoopMessages.Type type, String body) {
            frames.add(new Frame(type, body, peerId == null ? "" : peerId));
        }

        @Override
        public void sendUdp(CoopMessages.Type type, String body, long nowMillis) {
        }

        List<Frame> of(CoopMessages.Type type) {
            List<Frame> out = new ArrayList<>();
            for (Frame frame : frames) {
                if (frame.type() == type) {
                    out.add(frame);
                }
            }
            return out;
        }
    }

    private static final class NoopTransport implements CoopLiveCombatAuthority.Transport {
        @Override
        public void sendTcp(CoopMessages.Type type, String body) {
        }

        @Override
        public void sendUdp(CoopMessages.Type type, String body, long nowMillis) {
        }
    }
}
