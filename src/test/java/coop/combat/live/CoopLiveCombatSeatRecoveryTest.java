package coop.combat.live;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.combat.live.CoopCombatNetCodec.CombatInit;
import coop.combat.live.CoopCombatNetCodec.ShipSpawn;
import coop.net.CoopMessages;
import coop.testing.LogCapture;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.vector.Vector2f;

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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two ends of "the guest never got a ship": the authority must not retire a client before a seat
 * exists, and the client must say out loud that it opened an arena with no seat.
 *
 * <p>Plus the two diagnostics the drop-in fix lives or dies by: the member id has to be readable
 * from {@code getFleetMemberId()} alone, and the mirror-vs-engine comparison has to be in the log
 * once per battle rather than never (or 26 times a second).
 */
class CoopLiveCombatSeatRecoveryTest {

    private static final String BATTLE = "battle-seat-1";

    /** Every test starts a battle the authority's spawn gate has never seen a hull of. */
    @org.junit.jupiter.api.BeforeEach
    void resetSpawnGate() {
        coop.combat.CoopAuthoritySpawnGate.instance().reset();
    }

    // ---- authority: COMBAT_INIT is held until a seat exists --------------------------------------

    @Test
    void aClientWithoutASeatIsNotInitialisedAndGetsASecondInitWhenItsHullArrives() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = newAuthority(session, wire);

        // First frame: the mirror has not been deployed into this engine yet.
        authority.onFrame(engineOf(List.of()), Set.of("mem-p"), 1_000L);

        List<RecordingTransport.Frame> inits = wire.of(CoopMessages.Type.COMBAT_INIT);
        assertEquals(1, inits.size(), "the pre-R5 first-frame INIT still goes out, seat or not");
        assertEquals(0, decodeInit(inits.get(0)).initialPilotNetId());
        assertTrue(session.pilots().isEmpty());

        // A second later the drop-in deployment has spawned the partner's hull.
        authority.onFrame(engineOf(List.of(ship("mem-p"))), Set.of("mem-p"), 2_000L);

        inits = wire.of(CoopMessages.Type.COMBAT_INIT);
        assertEquals(2, inits.size(),
                "a client that had no seat must not count as initialised: the seat INIT has to follow");
        CombatInit late = decodeInit(inits.get(1));
        assertNotNull(late);
        assertEquals(1, late.initialPilotNetId(), "the late INIT carries the real seat");
        assertEquals("guest-1", late.partnerPlayerId());
        assertEquals(Map.of("guest-1", 1), session.pilots());
    }

    @Test
    void aSeatedClientIsInitialisedExactlyOnce() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = newAuthority(session, wire);

        authority.onFrame(engineOf(List.of(ship("mem-p"))), Set.of("mem-p"), 1_000L);
        authority.onFrame(engineOf(List.of(ship("mem-p"))), Set.of("mem-p"), 2_000L);

        assertEquals(1, wire.of(CoopMessages.Type.COMBAT_INIT).size(),
                "the normal case keeps its single INIT frame");
        assertEquals(1, decodeInit(wire.of(CoopMessages.Type.COMBAT_INIT).get(0))
                .initialPilotNetId());
    }

    @Test
    void theInitLineNamesTheSeatAndTheRecipientEvenForOneClient() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        LogCapture log = LogCapture.attach(CoopLiveCombatAuthority.class);
        try {
            newAuthority(session, new RecordingTransport())
                    .onFrame(engineOf(List.of(ship("mem-p"))), Set.of("mem-p"), 1_000L);
        } finally {
            log.detach();
        }
        String initLine = log.messages().stream()
                .filter(m -> m.contains("COMBAT_INIT") && m.contains("seatNetId=1"))
                .findFirst().orElse("");
        assertTrue(initLine.contains("recipient=guest-1"),
                "the 1:1 case must name its recipient too: " + log.messages());
    }

    // ---- authority: the discovery diagnostics ---------------------------------------------------

    @Test
    void aHullThatOnlyAnswersGetFleetMemberIdIsStillMatchedToItsOwner() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("pilot-a", "Alice");
        session.beginAuthorityBattle(BATTLE);
        CoopLiveCombatAuthority authority = newAuthority(session, new RecordingTransport());

        ShipSpawn spawn = authority.discoverNewShips(BATTLE,
                List.of(shipWithoutMemberObject("mem-a")),
                Map.of("pilot-a", Set.of("mem-a"))).get(0);

        assertEquals("mem-a", spawn.fleetMemberId());
        assertEquals("pilot-a", spawn.ownerPlayerId(),
                "getFleetMemberId() alone is enough to say whose hull this is");
    }

    @Test
    void theMirrorVersusEngineLineIsLoggedOncePerBattle() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        CoopLiveCombatAuthority authority = newAuthority(session, new RecordingTransport());
        LogCapture log = LogCapture.attach(CoopLiveCombatAuthority.class);
        try {
            authority.onFrame(engineOf(List.of(ship("mem-owner"))), Set.of("mem-p"), 1_000L);
            authority.onFrame(engineOf(List.of(ship("mem-owner2"))), Set.of("mem-p"), 1_100L);
        } finally {
            log.detach();
        }
        List<String> lines = log.messages().stream()
                .filter(m -> m.contains("mirror members=")).toList();
        assertEquals(1, lines.size(), "one diagnostic per battle, not one per frame: " + lines);
        assertTrue(lines.get(0).contains("matched=0"), lines.get(0));
        assertTrue(lines.get(0).contains("owner0NonFighter=1"), lines.get(0));
        assertTrue(lines.get(0).contains("firstSample=memberId=mem-owner"), lines.get(0));
    }

    @Test
    void fiveSecondsWithoutASingleMatchedHullWarnsOnce() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        CoopLiveCombatAuthority authority = newAuthority(session, new RecordingTransport());
        LogCapture log = LogCapture.attach(CoopLiveCombatAuthority.class);
        try {
            authority.onFrame(engineOf(List.of()), Set.of("mem-p"), 1_000L);
            authority.onFrame(engineOf(List.of()), Set.of("mem-p"), 4_000L);
            assertTrue(warningsAboutMissingHulls(log).isEmpty(), "four seconds in is too early");
            authority.onFrame(engineOf(List.of()), Set.of("mem-p"), 6_500L);
            authority.onFrame(engineOf(List.of()), Set.of("mem-p"), 7_000L);
        } finally {
            log.detach();
        }
        assertEquals(1, warningsAboutMissingHulls(log).size(),
                "one warning, at five seconds, and never again: " + log.warnings());
    }

    private static List<String> warningsAboutMissingHulls(LogCapture log) {
        return log.warnings().stream().filter(w -> w.contains("no hull was matched for")).toList();
    }

    // ---- client: the observer line ---------------------------------------------------------------

    @Test
    void theClientSaysItIsAnObserverExactlyOnce() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        // A seat that names a ship the stream never spawns: the arena opens, but this side has no
        // hull to fly, which is exactly the observer case. A seat of zero no longer opens an arena
        // at all (see CoopLiveCombatSession: "ship is not ready for battle, and it will not let me
        // steer"), so it cannot be used to reach this state any more.
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 42, List.of()), "host");
        assertTrue(session.isClientArenaActive(),
                "a real seat arms the arena launch; the frame below is what opens it");

        CoopLiveCombatClient client = new CoopLiveCombatClient(session, new NoopTransport(), "Alex");
        LogCapture log = LogCapture.attach(CoopLiveCombatClient.class);
        try {
            client.onFrame(engineOf(List.of()), 1f / 60f, List.of(), 1_000L);
            client.onFrame(engineOf(List.of()), 1f / 60f, List.of(), 1_100L);
        } finally {
            log.detach();
        }
        List<String> lines = log.messages().stream()
                .filter(m -> m.contains("observer - no seat")).toList();
        assertEquals(1, lines.size(), "one line per arena, not per frame: " + log.messages());
    }

    // ---- client: a seat-less INIT never opens an arena -------------------------------------------

    @Test
    void aSeatlessInitHoldsTheCampaignInsteadOfOpeningAnArena() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 0, List.of()), "host");

        assertFalse(session.isClientArenaActive(),
                "seat 0 would hand the player a dummy flagship that vanilla refuses to let them fly");
        assertTrue(session.isWaitingForSeat(), "the seat is still coming");
        assertNull(session.consumePendingClientLaunch(), "nothing may be launched yet");
    }

    @Test
    void aLaterInitWithARealSeatOpensTheArena() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 0, List.of()), "host");
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 42, List.of()), "host");

        assertFalse(session.isWaitingForSeat(), "the seat arrived; the wait is over");
        assertTrue(session.isClientArenaActive());
        assertEquals(42, session.pilotedShipNetId());
        assertNotNull(session.consumePendingClientLaunch());
    }

    @Test
    void theSeatWaitExpiresSoAGuestNeverWaitsForever() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 0, List.of()), "host");

        long since = System.currentTimeMillis();
        assertFalse(session.seatWaitExpired(since + 1_000L, 10_000L), "one second is not a timeout");
        assertTrue(session.seatWaitExpired(since + 10_001L, 10_000L));

        session.clearSeatWait();
        assertFalse(session.isWaitingForSeat(), "a cleared wait never expires twice");
    }

    // ---- fixtures ---------------------------------------------------------------------------------

    private static CoopLiveCombatAuthority newAuthority(CoopLiveCombatSession session,
                                                        CoopLiveCombatAuthority.Transport transport) {
        return new CoopLiveCombatAuthority(session, transport, () -> 0L, "Host");
    }

    private static CombatInit decodeInit(RecordingTransport.Frame frame) {
        return CoopCombatNetCodec.decodeInit(frame.body());
    }

    /** A hull answering the member id directly and owning no member object (the real-engine shape). */
    private static ShipAPI shipWithoutMemberObject(String fleetMemberId) {
        return (ShipAPI) Proxy.newProxyInstance(
                CoopLiveCombatSeatRecoveryTest.class.getClassLoader(),
                new Class<?>[]{ShipAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleetMemberId" -> fleetMemberId;
                    case "getFleetMember" -> null;
                    case "getOwner" -> 0;
                    case "isFighter" -> false;
                    case "isStationModule" -> false;
                    case "isAlive" -> true;
                    case "isHulk" -> false;
                    case "isRetreating" -> false;
                    case "getHitpoints", "getMaxHitpoints" -> 3_000f;
                    case "getCurrentCR" -> 0.7f;
                    case "getName" -> "ISS " + fleetMemberId;
                    case "getVariant" -> null;
                    case "getHullSpec" -> null;
                    case "getLocation" -> new Vector2f(0f, 0f);
                    case "getVelocity" -> new Vector2f(0f, 0f);
                    case "getFacing" -> 0f;
                    case "toString" -> "ship:" + fleetMemberId;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static ShipAPI ship(String memberId) {
        FleetMemberAPI member = (FleetMemberAPI) Proxy.newProxyInstance(
                CoopLiveCombatSeatRecoveryTest.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> memberId;
                    case "toString" -> "member:" + memberId;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        return (ShipAPI) Proxy.newProxyInstance(
                CoopLiveCombatSeatRecoveryTest.class.getClassLoader(),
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

    /** The engine surface both halves walk, with no arena behind it. */
    private static CombatEngineAPI engineOf(List<ShipAPI> ships) {
        List<ShipAPI> mutable = new ArrayList<>(ships);
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CoopLiveCombatSeatRecoveryTest.class.getClassLoader(),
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

    private static final class RecordingTransport implements CoopLiveCombatAuthority.Transport {
        record Frame(CoopMessages.Type type, String body, boolean udp) {
        }

        final List<Frame> frames = new ArrayList<>();
        final Map<CoopMessages.Type, Integer> counts = new LinkedHashMap<>();

        @Override
        public void sendTcp(CoopMessages.Type type, String body) {
            frames.add(new Frame(type, body, false));
            counts.merge(type, 1, Integer::sum);
        }

        @Override
        public void sendUdp(CoopMessages.Type type, String body, long nowMillis) {
            frames.add(new Frame(type, body, true));
            counts.merge(type, 1, Integer::sum);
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
