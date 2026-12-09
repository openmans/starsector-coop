package coop.combat.live;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.combat.live.CoopCombatNetCodec.CombatEvent;
import coop.combat.live.CoopCombatNetCodec.CombatInit;
import coop.combat.live.CoopCombatNetCodec.ShipSpawn;
import coop.net.CoopMessages;
import coop.pvp.CoopPvpResult;
import coop.pvp.CoopPvpSetup;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.vector.Vector2f;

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
 * R5: the PvP arena on the live-combat path, driven through the same frame the pump drives.
 *
 * <p>Three claims:
 * <ul>
 *   <li>the guest's hulls are the engine's side 1, and the authority stamps them with the guest's id,
 *       seats it on one and carries the two teams in the INIT;</li>
 *   <li>the duel ends when a side runs out of hulls, and the verdict goes to the guest exactly once;</li>
 *   <li>a non-PvP battle is untouched by any of it.</li>
 * </ul>
 */
class CoopLiveCombatPvpTest {

    private static final String BATTLE = "battle-pvp";
    private static final CoopPvpSetup SETUP = CoopPvpSetup.create(
            "arena-1", "host-player", "guest-1", "hound_Standard", "wolf_Standard");

    /** Every test starts a battle the authority's spawn gate has never seen a hull of. */
    @org.junit.jupiter.api.BeforeEach
    void resetSpawnGate() {
        coop.combat.CoopAuthoritySpawnGate.instance().reset();
    }

    @Test
    void theGuestHullOnSideOneIsTheGuests() {
        CoopLiveCombatSession session = armedSession();
        CoopLiveCombatAuthority authority = newAuthority(session, new NoopTransport());

        List<ShipSpawn> spawns = authority.discoverNewShips(BATTLE,
                List.of(ship(0, "mem-host", true), ship(1, "mem-guest", true)), Map.of());

        assertEquals(2, spawns.size());
        assertEquals("", spawns.get(0).ownerPlayerId(), "the host's own hull belongs to nobody remote");
        assertEquals("guest-1", spawns.get(1).ownerPlayerId(),
                "side 1 is the guest's team, so the spawn must name the guest");
        assertEquals(1, spawns.get(1).owner(), "the streamed side is still the authority's numbering");
        assertEquals(java.util.Set.of(2), session.ownedShipNetIds("guest-1"),
                "the guest's hulls are registered against it, which is what gates its input");
    }

    @Test
    void theGuestGetsTheSeatOnItsOwnHull() {
        CoopLiveCombatSession session = armedSession();
        CoopLiveCombatAuthority authority = newAuthority(session, new NoopTransport());

        authority.onFrame(engineOf(List.of(ship(0, "mem-host", true), ship(1, "mem-guest", true))),
                Map.of(), 1_000L);

        assertEquals(Map.of("guest-1", 2), session.pilots(),
                "netId 2 is the guest hull in discovery order and the guest is seated on it");
        assertEquals(2, session.pilotedShipNetId());
    }

    @Test
    void theInitCarriesTheTwoTeamsAndTheGuestsSeat() {
        CoopLiveCombatSession session = armedSession();
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = newAuthority(session, wire);

        authority.onFrame(engineOf(List.of(ship(0, "mem-host", true), ship(1, "mem-guest", true))),
                Map.of(), 1_000L);

        RecordingTransport.Frame frame = wire.first(CoopMessages.Type.COMBAT_INIT);
        assertNotNull(frame, "the arena must open with an INIT");
        CombatInit init = CoopCombatNetCodec.decodeInit(frame.body());
        assertNotNull(init);
        assertTrue(init.isPvp());
        assertEquals(BATTLE, init.battleId());
        assertEquals("guest-1", init.partnerPlayerId());
        assertEquals(2, init.initialPilotNetId());
        assertEquals(SETUP, init.pvp());
        assertFalse(init.observer());
    }

    @Test
    void whenTheGuestLosesItsLastHullTheHostWinsAndHearsItOnce() {
        CoopLiveCombatSession session = armedSession();
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = newAuthority(session, wire);
        MutableShip host = new MutableShip(0, "mem-host");
        MutableShip guest = new MutableShip(1, "mem-guest");

        authority.onFrame(engineOf(List.of(host.proxy(), guest.proxy())), Map.of(), 1_000L);
        assertNull(session.pvpResult(), "a live duel has no verdict");
        assertEquals(0, pvpResults(wire).size());

        guest.alive = false;
        authority.onFrame(engineOf(List.of(host.proxy(), guest.proxy())), Map.of(), 3_000L);

        CoopPvpResult result = session.pvpResult();
        assertNotNull(result, "losing the last hull must end the duel");
        assertEquals(SETUP.hostTeam(), result.winnerTeam());
        assertEquals("last_ship", result.reason());
        List<RecordingTransport.Frame> events = pvpResults(wire);
        assertEquals(1, events.size(), "the verdict is sent once, not per frame");
        CombatEvent event = CoopCombatNetCodec.decodeEvent(events.get(0).body());
        assertNotNull(event);
        assertEquals(CoopCombatNetCodec.EVT_PVP_RESULT, event.kind());
        assertEquals(SETUP.hostTeam(), event.argInt1());
        assertEquals("last_ship", event.text());

        // Another frame cannot resend it nor change the verdict.
        authority.onFrame(engineOf(List.of(host.proxy(), guest.proxy())), Map.of(), 4_000L);
        assertEquals(1, pvpResults(wire).size());
        assertEquals(result, session.pvpResult());
    }

    @Test
    void theHostLosingItsHullMakesTheGuestTheWinner() {
        CoopLiveCombatSession session = armedSession();
        CoopLiveCombatAuthority authority = newAuthority(session, new NoopTransport());
        MutableShip host = new MutableShip(0, "mem-host");
        MutableShip guest = new MutableShip(1, "mem-guest");

        authority.onFrame(engineOf(List.of(host.proxy(), guest.proxy())), Map.of(), 1_000L);
        host.alive = false;
        authority.onFrame(engineOf(List.of(host.proxy(), guest.proxy())), Map.of(), 3_000L);

        CoopPvpResult result = session.pvpResult();
        assertNotNull(result);
        assertEquals(SETUP.guestTeam(), result.winnerTeam());
    }

    @Test
    void aNonPvpBattleHasNoPvpGroupAndNoVerdict() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = newAuthority(session, wire);

        MutableShip host = new MutableShip(0, "mem-host");
        MutableShip partner = new MutableShip(0, "mem-guest");
        authority.onFrame(engineOf(List.of(host.proxy(), partner.proxy())), Map.of("guest-1",
                java.util.Set.of("mem-guest")), 1_000L);
        partner.alive = false;
        authority.onFrame(engineOf(List.of(host.proxy(), partner.proxy())), Map.of("guest-1",
                java.util.Set.of("mem-guest")), 3_000L);

        assertFalse(session.isPvpBattle());
        assertNull(session.pvpResult());
        CombatInit init = CoopCombatNetCodec.decodeInit(
                wire.first(CoopMessages.Type.COMBAT_INIT).body());
        assertNotNull(init);
        assertFalse(init.isPvp());
        assertEquals(0, pvpResults(wire).size(),
                "an ordinary co-op battle never sends a PvP verdict");
    }

    @Test
    void theAuthorityKeepsItsPvpSetupAcrossTheBattlesResetAndForgetsItWithTheBattle() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        assertTrue(session.armAuthorityForPvp(SETUP));
        session.beginAuthorityBattle(BATTLE);
        assertTrue(session.isPvpBattle());
        assertTrue(session.isTrainingBattle());
        assertEquals(SETUP.hostTeam(), session.pvpLocalTeam(),
                "the authority is the host, so its local team is the host's");

        session.endBattle();
        assertFalse(session.isPvpBattle());
        assertFalse(session.isTrainingBattle());
        assertNull(session.pvpSetup());
    }

    @Test
    void theClientSeesItsOwnHullOnSideZeroAndTheHostsOnSideOne() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 2,
                List.of(), false, SETUP), "host-player");

        assertTrue(session.isPvpBattle());
        assertTrue(session.isTrainingBattle());
        assertEquals(SETUP.guestTeam(), session.pvpLocalTeam());
        assertEquals(0, session.localEngineSideFor(1), "the guest's own streamed side is local 0");
        assertEquals(1, session.localEngineSideFor(0), "the host's hulls are local enemies");
    }

    @Test
    void aPrePvpOrOrdinaryInitLeavesTheSidesExactlyAsStreamed() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 2,
                List.of()), "host-player");
        assertFalse(session.isPvpBattle());
        assertEquals(0, session.localEngineSideFor(0));
        assertEquals(1, session.localEngineSideFor(1));
    }

    @Test
    void aClientWithoutItsOwnSeatCannotStartADuel() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        assertFalse(session.armAuthorityForPvp(new CoopPvpSetup("a", "host", "host", "h", "w",
                0, 1, 60L)));
        assertFalse(session.isPvpBattle());
    }

    // ---- plumbing -------------------------------------------------------------------------------

    /** The COMBAT_EVENT frames that are PvP verdicts; the stream also carries ship-lifecycle events. */
    private static List<RecordingTransport.Frame> pvpResults(RecordingTransport wire) {
        List<RecordingTransport.Frame> out = new ArrayList<>();
        for (RecordingTransport.Frame frame : wire.of(CoopMessages.Type.COMBAT_EVENT)) {
            CombatEvent event = CoopCombatNetCodec.decodeEvent(frame.body());
            if (event != null && CoopCombatNetCodec.EVT_PVP_RESULT.equals(event.kind())) {
                out.add(frame);
            }
        }
        return out;
    }

    private static CoopLiveCombatSession armedSession() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        assertTrue(session.armAuthorityForPvp(SETUP));
        session.beginAuthorityBattle(BATTLE);
        return session;
    }

    private static CoopLiveCombatAuthority newAuthority(CoopLiveCombatSession session,
                                                        CoopLiveCombatAuthority.Transport transport) {
        return new CoopLiveCombatAuthority(session, transport, () -> 1_000L, "Host");
    }

    /** One hull whose death a test can flip between frames. */
    private static final class MutableShip {
        final int owner;
        final String memberId;
        boolean alive = true;
        boolean hulk;

        MutableShip(int owner, String memberId) {
            this.owner = owner;
            this.memberId = memberId;
        }

        ShipAPI proxy() {
            return ship(owner, memberId, alive, hulk);
        }
    }

    private static ShipAPI ship(int owner, String memberId, boolean alive) {
        return ship(owner, memberId, alive, false);
    }

    /** A {@link ShipAPI} proxy answering only what ship discovery and the hull count read. */
    private static ShipAPI ship(int owner, String memberId, boolean alive, boolean hulk) {
        FleetMemberAPI member = (FleetMemberAPI) Proxy.newProxyInstance(
                CoopLiveCombatPvpTest.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> memberId;
                    case "toString" -> "member-" + memberId;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        return (ShipAPI) Proxy.newProxyInstance(
                CoopLiveCombatPvpTest.class.getClassLoader(),
                new Class<?>[]{ShipAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleetMember" -> member;
                    case "getOwner" -> owner;
                    case "isFighter" -> false;
                    case "isStationModule" -> false;
                    case "isAlive" -> alive;
                    case "isHulk" -> hulk;
                    case "isRetreating" -> false;
                    case "getHitpoints", "getMaxHitpoints" -> 2_000f;
                    case "getCurrentCR" -> 0.7f;
                    case "getName" -> "ISS " + memberId;
                    case "getLocation" -> new Vector2f(0f, 0f);
                    case "getVelocity" -> new Vector2f(0f, 0f);
                    case "getFacing" -> 0f;
                    case "toString" -> "ship-" + memberId;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    /** The engine surface {@code onFrame} walks, with no arena behind it. */
    private static CombatEngineAPI engineOf(List<ShipAPI> ships) {
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CoopLiveCombatPvpTest.class.getClassLoader(),
                new Class<?>[]{CombatEngineAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getShips" -> ships;
                    case "getMapWidth" -> 18_000f;
                    case "getMapHeight" -> 16_000f;
                    case "isPaused" -> false;
                    case "toString" -> "engine";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    /** Records the wire; only the two base methods exist, the addressed forms default onto them. */
    private static final class RecordingTransport implements CoopLiveCombatAuthority.Transport {
        record Frame(CoopMessages.Type type, String body, boolean udp) {
        }

        final List<Frame> frames = new ArrayList<>();

        @Override
        public void sendTcp(CoopMessages.Type type, String body) {
            frames.add(new Frame(type, body, false));
        }

        @Override
        public void sendUdp(CoopMessages.Type type, String body, long nowMillis) {
            frames.add(new Frame(type, body, true));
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

        Frame first(CoopMessages.Type type) {
            List<Frame> matching = of(type);
            return matching.isEmpty() ? null : matching.get(0);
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
