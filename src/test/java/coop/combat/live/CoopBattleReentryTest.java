package coop.combat.live;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.combat.live.CoopCombatNetCodec.CombatInit;
import coop.net.CoopMessages;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.vector.Vector2f;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8.9: returning to a battle that is still running after a link drop.
 *
 * <p>Three layers, each pinned where it can be: the pure decision (the table), the authority that
 * rebuilds the guest's arena (the INIT and the spawn replay), and the client session that arms the
 * arena again from that INIT. The pump's wiring is covered by {@code CoopBattleReentryPumpTest}.
 */
class CoopBattleReentryTest {

    private static final String BATTLE = "c69117fe";

    // ---- the decision table ----------------------------------------------------------------------

    @Test
    void aHostNeverReentersItsOwnBattle() {
        assertEquals(CoopBattleReentry.Action.NONE,
                CoopBattleReentry.decide(evidence(false, false, false, true, true, false, 3, true), false),
                "the authority has nothing to rebuild");
    }

    @Test
    void anArenaThatIsAlreadyOpenIsLeftAlone() {
        assertEquals(CoopBattleReentry.Action.NONE,
                CoopBattleReentry.decide(evidence(true, true, false, true, true, false, 3, true), false),
                "a live arena must not be re-armed over itself");
    }

    @Test
    void aClientThatIsItselfFightingIsNotPulledIntoAnotherArena() {
        assertEquals(CoopBattleReentry.Action.NONE,
                CoopBattleReentry.decide(evidence(true, false, true, true, false, false, 0, true), false),
                "the player is flying a real battle; a second one would throw them out of it");
    }

    @Test
    void anInitWithASeatRebuildsTheArenaAsAPilot() {
        assertEquals(CoopBattleReentry.Action.REJOIN_AS_PILOT,
                CoopBattleReentry.decide(evidence(true, false, false, true, true, false, 7, true), false));
    }

    @Test
    void anInitWithNoSeatRebuildsTheArenaAsAnObserver() {
        assertEquals(CoopBattleReentry.Action.REJOIN_AS_OBSERVER,
                CoopBattleReentry.decide(evidence(true, false, false, true, true, true, 0, true), false),
                "the authority could not give the hull back, so the player watches");
    }

    @Test
    void aSeatlessInitThatIsNotAnObserverKeepsWaitingForTheSeat() {
        assertEquals(CoopBattleReentry.Action.WAIT_FOR_INIT,
                CoopBattleReentry.decide(evidence(true, false, false, true, true, false, 0, true), false),
                "the existing seat wait owns that case");
    }

    @Test
    void aRunningBattleWithNoInitYetKeepsWaitingThenGivesUp() {
        assertTrue(CoopBattleReentry.decide(evidence(true, false, false, true, false, false, 0, false), false)
                        == CoopBattleReentry.Action.WAIT_FOR_INIT,
                "BATTLE_STATUS is proof the INIT is on its way");
        assertEquals(CoopBattleReentry.Action.GIVE_UP,
                CoopBattleReentry.decide(evidence(true, false, false, true, false, false, 0, false), true));
    }

    @Test
    void anArenaLostToADropWithNoBattleAnyMoreGivesUpAfterTheWait() {
        assertEquals(CoopBattleReentry.Action.WAIT_FOR_INIT,
                CoopBattleReentry.decide(evidence(true, false, false, false, false, false, 0, true), false),
                "an in-flight status still gets its chance");
        assertEquals(CoopBattleReentry.Action.GIVE_UP,
                CoopBattleReentry.decide(evidence(true, false, false, false, false, false, 0, true), true));
    }

    @Test
    void aPlainCampaignReconnectIsSilent() {
        assertEquals(CoopBattleReentry.Action.NONE,
                CoopBattleReentry.decide(evidence(true, false, false, false, false, false, 0, false), false),
                "nothing was lost, so nothing is announced");
        assertEquals(CoopBattleReentry.Action.NONE,
                CoopBattleReentry.decide(evidence(true, false, false, false, false, false, 0, false), true));
    }

    @Test
    void theWaitIsBoundedAndNeverExpiresEarly() {
        assertFalse(CoopBattleReentry.waitExpired(0L, 100_000L, 8_000L), "zero is not armed");
        assertFalse(CoopBattleReentry.waitExpired(10_000L, 9_999L, 8_000L), "a backwards clock");
        assertFalse(CoopBattleReentry.waitExpired(10_000L, 17_999L, 8_000L));
        assertTrue(CoopBattleReentry.waitExpired(10_000L, 18_000L, 8_000L));
        assertTrue(CoopBattleReentry.waitExpired(10_000L, 30_000L, 8_000L));
    }

    // ---- the authority hands the battle back -----------------------------------------------------

    @Test
    void aReturningClientGetsTheSameBattleItsSeatAndEverySpawn() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = new CoopLiveCombatAuthority(session, wire, () -> 1_000L, "Host");

        ShipAPI own = ship("mem-p");
        ShipAPI other = ship("mem-a");
        authority.onFrame(engineOf(List.of(own, other)), Set.of("mem-p"), 1_000L);
        assertEquals(1, wire.of(CoopMessages.Type.COMBAT_INIT).size(), "the battle opened with one INIT");

        // The socket dies and comes back; the battle never stopped.
        assertTrue(authority.resendInitForReconnectedClient("guest-1"));

        List<RecordingTransport.Frame> inits = wire.of(CoopMessages.Type.COMBAT_INIT);
        assertEquals(2, inits.size());
        CombatInit rebuilt = CoopCombatNetCodec.decodeInit(inits.get(1).body());
        assertEquals(BATTLE, rebuilt.battleId(), "the same arena, not a new fight");
        assertEquals("guest-1", rebuilt.partnerPlayerId());
        assertEquals(1, rebuilt.initialPilotNetId(), "the seat the client had before the drop");
        assertFalse(rebuilt.observer());

        // Every hull of the battle is announced again behind the INIT, or the client watches a map
        // with no ships on it.
        List<RecordingTransport.Frame> spawns = wire.of(CoopMessages.Type.COMBAT_SPAWN);
        int rebuiltAt = indexOfIdentity(wire.frames, inits.get(1));
        List<Integer> afterInit = new ArrayList<>();
        for (int i = rebuiltAt + 1; i < wire.frames.size(); i++) {
            RecordingTransport.Frame frame = wire.frames.get(i);
            if (frame.type() == CoopMessages.Type.COMBAT_SPAWN) {
                afterInit.add(CoopCombatNetCodec.decodeSpawn(frame.body()).netId());
            }
        }
        assertEquals(List.of(1, 2), afterInit, "both hulls were replayed: " + spawns);
    }

    @Test
    void aReturningClientWithNoHullLeftOpensAsAnObserver() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = new CoopLiveCombatAuthority(session, wire, () -> 1_000L, "Host");

        // A battle that has no hull of the guest's at all: the seat map is empty.
        authority.onFrame(engineOf(List.of(ship("mem-a"))), Set.of("mem-p"), 1_000L);
        assertTrue(authority.resendInitForReconnectedClient("guest-1"));

        List<RecordingTransport.Frame> inits = wire.of(CoopMessages.Type.COMBAT_INIT);
        assertEquals(2, inits.size(), "the seat-less first INIT plus the reconnect's: " + inits);
        CombatInit rebuilt = CoopCombatNetCodec.decodeInit(inits.get(1).body());
        assertTrue(rebuilt.observer(), "no seat to give back: the arena is a camera");
        assertEquals(0, rebuilt.initialPilotNetId());
    }

    @Test
    void aHullThatAppearsLaterUpgradesTheReturningObserverIntoItsSeat() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = new CoopLiveCombatAuthority(session, wire, () -> 1_000L, "Host");

        // One ShipAPI per hull, as the engine keeps it: a re-listed ship is the same object, so the
        // frame adds exactly one netId (the guest's hull) and the seat is netId 2.
        ShipAPI hullA = ship("mem-a");
        authority.onFrame(engineOf(List.of(hullA)), Set.of("mem-p"), 1_000L);
        assertTrue(authority.resendInitForReconnectedClient("guest-1"));

        // The guest's own hull is deployed after the reconnect. Its seat is assigned by the regular
        // frame, and the observer arena it rebuilt gets the seat upgrade on that same frame.
        authority.onFrame(engineOf(List.of(hullA, ship("mem-p"))), Set.of("mem-p"), 1_500L);

        List<RecordingTransport.Frame> inits = wire.of(CoopMessages.Type.COMBAT_INIT);
        assertEquals(3, inits.size(), "seat-less first, observer reconnect, then the upgrade: " + inits);
        CombatInit upgrade = CoopCombatNetCodec.decodeInit(inits.get(2).body());
        assertEquals(BATTLE, upgrade.battleId());
        assertFalse(upgrade.observer(), "the returning client is a pilot again");
        assertEquals(2, upgrade.initialPilotNetId(),
                "seated in its own hull: netId 1 is the hull that was already streamed");
    }

    /** Identity, not record equality: the replay deliberately repeats an earlier frame's body. */
    private static int indexOfIdentity(List<RecordingTransport.Frame> frames,
                                       RecordingTransport.Frame target) {
        for (int i = 0; i < frames.size(); i++) {
            if (frames.get(i) == target) {
                return i;
            }
        }
        return -1;
    }

    @Test
    void anAuthorityWithNoBattleRefusesToRebuildOne() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = new CoopLiveCombatAuthority(session, wire, () -> 1_000L, "Host");

        assertFalse(authority.resendInitForReconnectedClient("guest-1"),
                "no combat frame yet: there is no arena to hand back");
        assertTrue(wire.of(CoopMessages.Type.COMBAT_INIT).isEmpty());
    }

    @Test
    void aStrangerIsNotGivenSomebodyElsesBattle() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = new CoopLiveCombatAuthority(session, wire, () -> 1_000L, "Host");
        authority.onFrame(engineOf(List.of(ship("mem-p"))), Set.of("mem-p"), 1_000L);
        int before = wire.frames.size();

        assertFalse(authority.resendInitForReconnectedClient("somebody-else"));
        assertEquals(before, wire.frames.size(), "not a client of this battle, no arena for it");
    }

    // ---- the client arms its arena again from the INIT ------------------------------------------

    @Test
    void anInitAfterTheDropArmsTheArenaOnTheSameBattleAndSeat() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 5, List.of()), "host");
        assertNotNull(session.consumePendingClientLaunch(), "the first arena opened");
        // The link dies: the pump resets the client session, exactly as the drop path does.
        session.reset();
        assertEquals(CoopLiveCombatSession.Role.NONE, session.role());

        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 5, List.of()), "host");

        CombatInit rebuilt = session.consumePendingClientLaunch();
        assertNotNull(rebuilt, "the rebuilt arena launches");
        assertEquals(BATTLE, rebuilt.battleId(), "the same battle, not a new one");
        assertEquals(5, rebuilt.initialPilotNetId(), "the same seat");
        assertFalse(session.isObserverClient());
    }

    @Test
    void anObserverInitAfterTheDropArmsTheArenaWithNoSeat() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.reset();

        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 0, List.of(), true), "host");

        assertTrue(session.isObserverClient());
        assertNotNull(session.consumePendingClientLaunch(), "an observer arena opens without a seat");
        assertTrue(session.isClientArenaOpen());
        assertNull(session.consumePendingClientLaunch(), "and only once");
    }

    @Test
    void anObserverArenaThatGetsAHullBackBecomesACockpit() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "guest-1", 0, List.of(), true), "host");
        assertNotNull(session.consumePendingClientLaunch());

        session.takeSeatInObserverArena(9);

        assertFalse(session.isObserverClient(), "the camera is the pilot's now");
        assertEquals(9, session.pilotedShipNetId());
        assertTrue(session.isClientArenaActive(), "the arena the reconnect rebuilt keeps running");

        // A role that is not a client has no arena to upgrade.
        session.reset();
        session.takeSeatInObserverArena(9);
        assertEquals(0, session.pilotedShipNetId());
    }

    // ---- fixtures --------------------------------------------------------------------------------

    private static CoopBattleReentry.Evidence evidence(boolean guest, boolean arenaOpen,
                                                       boolean ownBattle, boolean peerBattle,
                                                       boolean initForBattle, boolean initObserver,
                                                       int seat, boolean arenaLost) {
        return new CoopBattleReentry.Evidence(guest, arenaOpen, ownBattle, peerBattle,
                initForBattle, initObserver, seat, arenaLost);
    }

    /** A hull answering both the direct member id and the member object (the deployed shape). */
    private static ShipAPI ship(String memberId) {
        FleetMemberAPI member = (FleetMemberAPI) Proxy.newProxyInstance(
                CoopBattleReentryTest.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> memberId;
                    case "toString" -> "member:" + memberId;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        return (ShipAPI) Proxy.newProxyInstance(
                CoopBattleReentryTest.class.getClassLoader(),
                new Class<?>[]{ShipAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleetMemberId" -> memberId;
                    case "getFleetMember" -> member;
                    case "getOwner" -> 0;
                    case "isFighter", "isStationModule" -> false;
                    case "isAlive" -> true;
                    case "isHulk" -> false;
                    case "isRetreating" -> false;
                    case "getHitpoints", "getMaxHitpoints" -> 3_000f;
                    case "getCurrentCR" -> 0.7f;
                    case "getName" -> "ISS " + memberId;
                    case "getVariant", "getHullSpec" -> null;
                    case "getLocation", "getVelocity" -> new Vector2f(0f, 0f);
                    case "getFacing" -> 0f;
                    case "toString" -> "ship:" + memberId;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    /** The engine surface the authority walks, with no arena behind it. */
    private static CombatEngineAPI engineOf(List<ShipAPI> ships) {
        List<ShipAPI> mutable = new ArrayList<>(ships);
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CoopBattleReentryTest.class.getClassLoader(),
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
        record Frame(CoopMessages.Type type, String body, String recipient) {
        }

        final List<Frame> frames = new ArrayList<>();

        @Override
        public void sendTcp(CoopMessages.Type type, String body) {
            frames.add(new Frame(type, body, ""));
        }

        @Override
        public void sendTcp(String recipient, CoopMessages.Type type, String body) {
            frames.add(new Frame(type, body, recipient));
        }

        @Override
        public void sendUdp(CoopMessages.Type type, String body, long nowMillis) {
        }

        List<Frame> of(CoopMessages.Type type) {
            List<Frame> matching = new ArrayList<>();
            for (Frame frame : frames) {
                if (frame.type() == type) {
                    matching.add(frame);
                }
            }
            return matching;
        }
    }
}
