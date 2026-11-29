package coop.combat.live;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.combat.live.CoopCombatNetCodec.CombatInit;
import coop.net.CoopMessages;
import coop.testing.LogCapture;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.vector.Vector2f;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JOIN_AI is an arena-observer join: the fleet fights under the authority's AI, the guest gets a
 * seat-less puppet arena with the observer flag set, and nothing it presses reaches a hull.
 */
class CoopLiveCombatObserverTest {

    private static final String BATTLE = "battle-observer-1";

    @Test
    void anObserverClientOpensASeatlessArenaFromItsInit() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 0, List.of(), true),
                "host");

        assertTrue(session.isObserverClient(), "observer=true is the arena's mode");
        assertTrue(session.isClientArenaActive(), "the observer arena must launch immediately");
        assertFalse(session.isWaitingForSeat(), "there is no seat to wait for");
        assertNotNull(session.consumePendingClientLaunch());
    }

    @Test
    void aSeatlessNonObserverStillWaitsForASeat() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 0, List.of(), false),
                "host");

        assertFalse(session.isObserverClient());
        assertTrue(session.isWaitingForSeat(),
                "the pre-observer behaviour is unchanged: a seatless pilot INIT holds the campaign");
        assertFalse(session.isClientArenaActive());
    }

    @Test
    void theAuthoritySendsAnObserverInitWithNoSeatAndNeverSeatsTheObserver() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armObserverForClient("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = new CoopLiveCombatAuthority(
                session, wire, () -> 0L, "Host");

        // The observer's hull IS in the engine: the fleet joins as an AI ally, but the guest is
        // still not a pilot, so no seat may be picked for it.
        authority.onFrame(engineOf(List.of(ship("mem-p"))),
                Map.of("guest-1", Set.of("mem-p")), 1_000L);

        List<RecordingTransport.Frame> inits = wire.of(CoopMessages.Type.COMBAT_INIT);
        assertEquals(1, inits.size(), "one observer INIT per client");
        CombatInit init = CoopCombatNetCodec.decodeInit(inits.get(0).body());
        assertNotNull(init);
        assertTrue(init.observer(), "the frame must say observer=true");
        assertEquals(0, init.initialPilotNetId(), "an observer has no pilot seat");
        assertEquals("guest-1", init.partnerPlayerId());
        assertTrue(session.pilots().isEmpty(), "the observer must never appear in the pilot map");
        assertTrue(session.isObserverPlayer("guest-1"));

        // And it is not re-sent every frame: an observer INIT is complete, not a held seat.
        authority.onFrame(engineOf(List.of(ship("mem-p"))),
                Map.of("guest-1", Set.of("mem-p")), 2_000L);
        assertEquals(1, wire.of(CoopMessages.Type.COMBAT_INIT).size());
    }

    @Test
    void anObserverArenaSendsNoInputAndDoesNotReportTheExpectedModeAsAFault() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 0, List.of(), true),
                "host");
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, wire, "Alex");

        LogCapture log = LogCapture.attach(CoopLiveCombatClient.class);
        try {
            client.onFrame(engineOf(List.of()), 1f / 60f, List.of(), 1_000L);
            client.onFrame(engineOf(List.of()), 1f / 60f, List.of(), 1_100L);
            client.onFrame(engineOf(List.of()), 1f / 60f, List.of(), 2_500L);
        } finally {
            log.detach();
        }

        assertTrue(wire.frames.isEmpty(),
                "an observer sends no input, switches, or pauses: " + wire.frames);
        assertTrue(log.messages().stream().noneMatch(m -> m.contains("observer - no seat")),
                "the observer mode is expected, not a missing seat: " + log.messages());
    }

    @Test
    void theObserverCameraCentresOnTheLiveShipsAndFallsBackToTheMapCentre() {
        Vector2f centre = CoopLiveCombatClient.centerOf(
                List.of(shipAt(1000f, 2000f), shipAt(3000f, 4000f)), 900f, 900f);
        assertEquals(2000f, centre.x, 0.01f);
        assertEquals(3000f, centre.y, 0.01f);

        Vector2f fallback = CoopLiveCombatClient.centerOf(List.of(), 9000f, 8000f);
        assertEquals(9000f, fallback.x, 0.01f);
        assertEquals(8000f, fallback.y, 0.01f);
    }

    // ---- fixtures ---------------------------------------------------------------------------------

    private static ShipAPI ship(String memberId) {
        FleetMemberAPI member = (FleetMemberAPI) Proxy.newProxyInstance(
                CoopLiveCombatObserverTest.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> memberId;
                    case "toString" -> "member:" + memberId;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        return (ShipAPI) Proxy.newProxyInstance(
                CoopLiveCombatObserverTest.class.getClassLoader(),
                new Class<?>[]{ShipAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleetMemberId" -> memberId;
                    case "getFleetMember" -> member;
                    case "getOwner" -> 0;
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

    private static ShipAPI shipAt(float x, float y) {
        return (ShipAPI) Proxy.newProxyInstance(
                CoopLiveCombatObserverTest.class.getClassLoader(),
                new Class<?>[]{ShipAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isAlive" -> true;
                    case "isHulk" -> false;
                    case "getLocation" -> new Vector2f(x, y);
                    case "toString" -> "shipAt:" + x + "," + y;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static CombatEngineAPI engineOf(List<ShipAPI> ships) {
        List<ShipAPI> mutable = new ArrayList<>(ships);
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CoopLiveCombatObserverTest.class.getClassLoader(),
                new Class<?>[]{CombatEngineAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getShips" -> mutable;
                    case "getMapWidth" -> 18_000f;
                    case "getMapHeight" -> 16_000f;
                    case "isPaused" -> false;
                    case "getPlayerShip" -> null;
                    case "getFleetManager" -> null;
                    case "getViewport" -> null;
                    case "toString" -> "engine";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static final class RecordingTransport implements CoopLiveCombatAuthority.Transport {
        record Frame(CoopMessages.Type type, String body) {
        }

        final List<Frame> frames = new ArrayList<>();

        @Override
        public void sendTcp(CoopMessages.Type type, String body) {
            frames.add(new Frame(type, body));
        }

        @Override
        public void sendUdp(CoopMessages.Type type, String body, long nowMillis) {
            frames.add(new Frame(type, body));
        }

        List<Frame> of(CoopMessages.Type type) {
            return frames.stream().filter(f -> f.type() == type).toList();
        }
    }
}
