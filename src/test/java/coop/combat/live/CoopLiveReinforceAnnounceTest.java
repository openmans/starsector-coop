package coop.combat.live;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.combat.CoopReinforcement;
import coop.combat.live.CoopCombatNetCodec.CombatInit;
import coop.combat.live.CoopCombatNetCodec.ShipSpawn;
import coop.net.CoopMessages;
import coop.testing.LogCapture;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.vector.Vector2f;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A hull that joins a live co-op battle after the initial deploy (a vanilla reinforcement called by
 * the player) must be announced by the authority and built on the partner's client; and a hull the
 * client arena's own engine deployed locally must be turned into a reinforcement request instead of
 * staying visible only on the caller's screen.
 */
class CoopLiveReinforceAnnounceTest {

    private static final String BATTLE = "battle-reinforce";

    private record Wire(CoopMessages.Type type, String body) {
    }

    private static final class RecordingTransport implements CoopLiveCombatAuthority.Transport {
        final List<Wire> wire = new ArrayList<>();

        @Override
        public void sendTcp(CoopMessages.Type type, String body) {
            wire.add(new Wire(type, body));
        }

        @Override
        public void sendUdp(CoopMessages.Type type, String body, long nowMillis) {
        }

        List<ShipSpawn> spawns() {
            List<ShipSpawn> out = new ArrayList<>();
            for (Wire w : wire) {
                if (w.type() == CoopMessages.Type.COMBAT_SPAWN) {
                    ShipSpawn sp = CoopCombatNetCodec.decodeSpawn(w.body());
                    if (sp != null) {
                        out.add(sp);
                    }
                }
            }
            return out;
        }
    }

    // ---- authority announce path ---------------------------------------------------------------

    @Test
    void aMidBattleAuthorityHullIsAnnouncedWithItsFullIdentity() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = new CoopLiveCombatAuthority(session, wire,
                () -> 1_000L, "Host");

        List<ShipAPI> ships = new ArrayList<>();
        ships.add(ship(0, "host-1", "apogee", "ISS Host One"));
        ships.add(ship(0, "mirror-1", "hammerhead", "ISS Partner One"));
        CombatEngineAPI engine = engineOf(ships);

        LogCapture log = LogCapture.attach(CoopLiveCombatAuthority.class);
        try {
            authority.onFrame(engine, Map.of("guest-1", Set.of("mirror-1")), 1_000L);
            assertEquals(2, wire.spawns().size(), "the initial deploy is announced");

            ships.add(ship(0, "host-2", "manticore", "ISS Reinforce"));
            authority.onFrame(engine, Map.of("guest-1", Set.of("mirror-1")), 1_100L);
        } finally {
            log.detach();
        }

        ShipSpawn mid = null;
        for (ShipSpawn sp : wire.spawns()) {
            if ("host-2".equals(sp.fleetMemberId())) {
                mid = sp;
            }
        }
        assertNotNull(mid, "the mid-battle reinforcement hull must be announced over COMBAT_SPAWN");
        assertEquals("manticore", mid.hullId(), "same hull id as the authority hull");
        assertEquals("ISS Reinforce", mid.shipName(), "same ship name");
        assertEquals(0, mid.owner(), "same team");
        String netIdToken = "netId=" + mid.netId();
        assertTrue(log.messages().stream().anyMatch(m -> m.contains("mid-battle hull announced")
                        && m.contains("member=host-2") && m.contains("hull=manticore")
                        && m.contains("name=\"ISS Reinforce\"") && m.contains(netIdToken)),
                "authority logs the announcement with identity: " + log.messages());
    }

    // ---- client receive path -------------------------------------------------------------------

    @Test
    void theClientBuildsAMidBattleSpawnAndLogsItsIdentity() throws Exception {
        CoopLiveCombatSession session = clientSession();
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, wire, "Alex");

        FakeFleet fleet = new FakeFleet();
        List<ShipAPI> arenaShips = new ArrayList<>();
        CombatEngineAPI engine = engineOf(arenaShips, fleet);

        LogCapture log = LogCapture.attach(CoopLiveCombatClient.class);
        try {
            client.onFrame(engine, 1f / 60f, List.of(), 1_000L);

            session.enqueueSpawn(new ShipSpawn(BATTLE, 2, 0, "", "mirror-mem-2",
                    "manticore", "manticore_Standard", "ISS Reinforce", 10, 10,
                    List.of(), List.of(), List.of(), List.of(),
                    0f, -3000f, 90f, 0f, 0f, 2_000f, 2_400f, 0.7f, false, false, 0));
            client.onFrame(engine, 1f / 60f, List.of(), 4_500L);
        } finally {
            log.detach();
        }

        ShipAPI created = shipsByNetId(client).get(2);
        assertNotNull(created, "the partner's client must create the mid-battle hull");
        assertEquals(0, created.getOwner(), "on the own side");
        assertTrue(log.messages().stream().anyMatch(m -> m.contains("mid-battle hull netId=2")
                        && m.contains("member=mirror-mem-2") && m.contains("hull=manticore")
                        && m.contains("name=\"ISS Reinforce\"") && m.contains("owner=0")),
                "client logs the mid-battle hull identity: " + log.messages());
    }

    // ---- client local-deploy conversion --------------------------------------------------------

    @Test
    @SuppressWarnings("unchecked")
    void aHullTheArenaEngineDeployedLocallyBecomesARequestEvenWithAForeignMemberId()
            throws Exception {
        CoopLiveCombatSession session = clientSession();
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, wire, "Alex");
        client.setReinforcementRosterSourceForTest(() -> List.of(
                new CoopReinforcement.Candidate("camp-flagship", "apogee", true, false, false,
                        false, false),
                new CoopReinforcement.Candidate("camp-hammer", "hammerhead", false, false, false,
                        false, false)));

        FakeFleet fleet = new FakeFleet();
        List<ShipAPI> arenaShips = new ArrayList<>();
        CombatEngineAPI engine = engineOf(arenaShips, fleet);

        LogCapture log = LogCapture.attach(CoopLiveCombatClient.class);
        try {
            // Frame 1 inside the grace window: empty arena, nothing but furniture yet.
            client.onFrame(engine, 1f / 60f, List.of(), 1_000L);

            // Later the arena's own engine deploys a hull (vanilla reinforcement prompt): its fleet
            // member id is a projected/arena id, NOT the campaign fleet id from the roster.
            arenaShips.add(localHull(0, "arena-proj-91", "hammerhead", "ISS Local"));
            client.onFrame(engine, 1f / 60f, List.of(), 6_000L);

            // Next scan must not ask a second time for the same local hull.
            client.onFrame(engine, 1f / 60f, List.of(), 7_200L);
        } finally {
            log.detach();
        }

        List<CoopReinforcement.Request> requests = new ArrayList<>();
        for (Wire w : wire.wire) {
            if (w.type() == CoopMessages.Type.COMBAT_REINFORCE) {
                CoopReinforcement.Request req = CoopReinforcement.Request.decode(w.body());
                if (req != null) {
                    requests.add(req);
                }
            }
        }
        assertEquals(1, requests.size(), "exactly one request for the local hull: " + requests);
        CoopReinforcement.Request req = requests.get(0);
        assertEquals(CoopReinforcement.State.REQUESTED, req.state());
        assertEquals("camp-hammer", req.memberId(),
                "the request names the matching hull of the player's campaign fleet");
        assertEquals("hammerhead", req.hullId());
        assertEquals(BATTLE, req.battleId());
        assertTrue(log.messages().stream().anyMatch(m -> m.contains("this arena deployed")
                        && m.contains("member=arena-proj-91") && m.contains("hull=hammerhead")
                        && m.contains("campaign member=camp-hammer")),
                "the local-deploy conversion is logged with both identities: " + log.messages());

        // The verdict names the authority's mirror member id; the campaign hull whose request was
        // in flight must still be released and settled.
        Map<String, ?> inFlight = (Map<String, ?>) field(client, "reinforcementInFlight");
        assertEquals(1, inFlight.size());
        client.noteReinforcementVerdict(new CoopReinforcement.Request(BATTLE, "mirror-id-99",
                "hammerhead", CoopReinforcement.State.GRANTED, CoopReinforcement.Reason.NONE));
        assertEquals(0, inFlight.size(), "the in-flight campaign request is released by hull id");
        Set<String> settled = (Set<String>) field(client, "reinforcementSettled");
        assertTrue(settled.contains("camp-hammer"), "the campaign hull is marked settled");
        assertTrue(settled.contains("mirror-id-99"), "and so is the authority's id");
    }

    // ---- fixtures ------------------------------------------------------------------------------

    private static CoopLiveCombatSession clientSession() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 5,
                List.of()), "host");
        return session;
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, ShipAPI> shipsByNetId(CoopLiveCombatClient client) throws Exception {
        return (Map<Integer, ShipAPI>) field(client, "shipsByNetId");
    }

    private static ShipAPI ship(int owner, String memberId, String hullId, String name) {
        return (ShipAPI) Proxy.newProxyInstance(
                CoopLiveReinforceAnnounceTest.class.getClassLoader(),
                new Class<?>[]{ShipAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleetMemberId" -> memberId;
                    case "getFleetMember" -> fleetMember(memberId);
                    case "getOwner" -> owner;
                    case "isFighter", "isDrone", "isStationModule" -> false;
                    case "isAlive" -> true;
                    case "isHulk" -> false;
                    case "isRetreating" -> false;
                    case "getHitpoints", "getMaxHitpoints" -> 1000f;
                    case "getCurrentCR" -> 0.7f;
                    case "getHullSpec" -> hullSpec(hullId);
                    case "getVariant" -> null;
                    case "getName" -> name;
                    case "getLocation", "getVelocity" -> new Vector2f(0f, 0f);
                    case "getFacing" -> 0f;
                    case "toString" -> "ship-" + memberId;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static Object hullSpec(String hullId) {
        Class<?> hullSpecClass;
        try {
            hullSpecClass = Class.forName("com.fs.starfarer.api.combat.ShipHullSpecAPI");
        } catch (ClassNotFoundException ex) {
            throw new IllegalStateException(ex);
        }
        return Proxy.newProxyInstance(CoopLiveReinforceAnnounceTest.class.getClassLoader(),
                new Class<?>[]{hullSpecClass},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getHullId" -> hullId;
                    case "toString" -> "hullspec-" + hullId;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static FleetMemberAPI fleetMember(String memberId) {
        return (FleetMemberAPI) Proxy.newProxyInstance(
                CoopLiveReinforceAnnounceTest.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> memberId;
                    case "toString" -> "member-" + memberId;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static CombatEngineAPI engineOf(List<ShipAPI> ships) {
        return engineOf(ships, null);
    }

    private static CombatEngineAPI engineOf(List<ShipAPI> ships, FakeFleet fleet) {
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CoopLiveReinforceAnnounceTest.class.getClassLoader(),
                new Class<?>[]{CombatEngineAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getShips" -> ships;
                    case "getFleetManager" -> fleet == null ? null : fleet.proxy;
                    case "getMapWidth" -> 18_000f;
                    case "getMapHeight" -> 16_000f;
                    case "isPaused", "isInCampaign" -> false;
                    case "getPlayerShip", "getViewport", "getContext" -> null;
                    case "getCustomData" -> new java.util.HashMap<String, Object>();
                    case "toString" -> "engine";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    /** A fleet manager that accepts every spawn and returns a minimal puppet hull. */
    private static final class FakeFleet {
        final CombatFleetManagerAPI proxy;
        final List<ShipAPI> spawned = new ArrayList<>();

        FakeFleet() {
            proxy = (CombatFleetManagerAPI) Proxy.newProxyInstance(
                    CoopLiveReinforceAnnounceTest.class.getClassLoader(),
                    new Class<?>[]{CombatFleetManagerAPI.class},
                    (self, method, args) -> switch (method.getName()) {
                        case "spawnShipOrWing", "spawnFleetMember" -> {
                            ShipAPI hull = ship(0, "spawned-" + spawned.size(), "unknown", "Hull");
                            spawned.add(hull);
                            yield hull;
                        }
                        case "setSuppressDeploymentMessages" -> null;
                        case "toString" -> "fake-fleet";
                        case "hashCode" -> System.identityHashCode(self);
                        case "equals" -> self == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
        }
    }

    /** A ship the arena's own engine deployed locally: no spawn frame, projected member id. */
    private static ShipAPI localHull(int owner, String memberId, String hullId, String name) {
        return ship(owner, memberId, hullId, name);
    }
}
