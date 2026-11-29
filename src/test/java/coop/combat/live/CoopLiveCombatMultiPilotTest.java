package coop.combat.live;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.combat.live.CoopCombatNetCodec.CombatEvent;
import coop.combat.live.CoopCombatNetCodec.CombatInit;
import coop.combat.live.CoopCombatNetCodec.PilotInput;
import coop.net.CoopMessages;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.vector.Vector2f;

import java.lang.reflect.InvocationTargetException;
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
 * R5-2 M2: two pilots in one battle.
 *
 * <p>The claims pinned here, in the order they matter:
 * <ul>
 *   <li>input is per player - A's packets never move, refresh or time out B's ship, and a packet
 *       that names a ship another pilot owns is dropped;</li>
 *   <li>each client is seated from its OWN hulls and told so with an {@code EVT_PILOT_SWITCH}
 *       addressed to it; nobody is handed somebody else's ship;</li>
 *   <li>a client applies only the pilot switches addressed to it; the pump refuses a
 *       {@code COMBAT_INIT} that names another pilot;</li>
 *   <li>a pilot that leaves loses its seat (ship back to the vanilla AI) while the other keeps
 *       flying and keeps receiving frames;</li>
 *   <li>with ONE client the wire is byte-for-byte the pre-R5 one: the same INIT body, the same
 *       unaddressed pilot switch, the same 11-field event encoding.</li>
 * </ul>
 */
class CoopLiveCombatMultiPilotTest {

    private static final String BATTLE = "battle-2p";
    private static final String PILOT_A = "pilot-a";
    private static final String PILOT_B = "pilot-b";

    // ---- 1. per-pilot input slots ----------------------------------------------------------------

    @Test
    void eachPilotKeepsItsOwnInputSlotAndSequenceNumber() {
        CoopLiveCombatSession session = twoClientAuthority();

        session.acceptPilotInput(PILOT_A, input(BATTLE, 5, 1, CoopCombatNetCodec.CMD_ACCEL), 2_000L);
        assertEquals(5, session.latestPilotInput(PILOT_A).seq());
        assertNull(session.latestPilotInput(PILOT_B),
                "a packet from one pilot must not appear in another pilot's slot");
        assertEquals(0L, session.latestPilotInputAtMillis(PILOT_B));

        // A stale packet is stale for ITS pilot only: B's first packet (seq 1) is still fresh.
        session.acceptPilotInput(PILOT_A, input(BATTLE, 4, 1, 0), 2_010L);
        assertEquals(5, session.latestPilotInput(PILOT_A).seq(), "an older seq must not overwrite");
        session.acceptPilotInput(PILOT_B, input(BATTLE, 1, 2, CoopCombatNetCodec.CMD_TURN_LEFT), 2_020L);
        assertEquals(1, session.latestPilotInput(PILOT_B).seq(),
                "each pilot's sequence numbers are independent");
        assertEquals(2_020L, session.latestPilotInputAtMillis(PILOT_B));

        // B's packet must not refresh A's liveness clock, or A would never time out.
        assertEquals(2_000L, session.latestPilotInputAtMillis(PILOT_A));

        // The 1:1 view is still the partner's stream, not "whatever arrived last".
        assertEquals(PILOT_A, session.partnerPlayerId());
        assertEquals(5, session.latestPilotInput().seq());
        assertEquals(2_000L, session.latestPilotInputAtMillis());
    }

    @Test
    void legacyInputCallWithoutASenderStillMeansThePartner() {
        CoopLiveCombatSession session = twoClientAuthority();

        session.acceptPilotInput(input(BATTLE, 7, 1, CoopCombatNetCodec.CMD_ACCEL), 3_000L);

        assertEquals(7, session.latestPilotInput(PILOT_A).seq(),
                "the pre-R5 call fills the partner's slot");
        assertNull(session.latestPilotInput(PILOT_B));
        assertEquals(7, session.latestPilotInput().seq());
        assertEquals(3_000L, session.latestPilotInputAtMillis());
    }

    @Test
    void anInputThatNamesAnotherPilotsHullIsDropped() {
        CoopLiveCombatSession session = twoClientAuthority();
        session.addOwnedShipNetId(PILOT_A, 1);
        session.addOwnedShipNetId(PILOT_B, 2);

        session.acceptPilotInput(PILOT_B, input(BATTLE, 3, 1, CoopCombatNetCodec.CMD_ACCEL), 4_000L);
        assertNull(session.latestPilotInput(PILOT_B),
                "B must not be able to steer (or even claim) A's hull");
        assertNull(session.latestPilotInput(PILOT_A),
                "and the packet must not land in A's slot either");

        session.acceptPilotInput(PILOT_B, input(BATTLE, 4, 2, CoopCombatNetCodec.CMD_ACCEL), 4_010L);
        assertNotNull(session.latestPilotInput(PILOT_B), "its own hull is fine");
        assertEquals(4_010L, session.latestPilotInputAtMillis(PILOT_B));

        // A sender that is not a client of a multi-client battle is nobody.
        session.acceptPilotInput("intruder", input(BATTLE, 1, 1, CoopCombatNetCodec.CMD_ACCEL), 4_020L);
        assertEquals(4_010L, session.latestPilotInputAtMillis(PILOT_B));
        assertNull(session.latestPilotInput("intruder"));
    }

    @Test
    void aOneToOneBattleStillAcceptsItsPartnerUnderAnySenderSpelling() {
        // 1:1 tolerance: with one client every packet is that client's, even if the wire token
        // differs from the full id the session was armed with.
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForClient(PILOT_A, "Alice");
        session.beginAuthorityBattle(BATTLE);
        session.addOwnedShipNetId(PILOT_A, 1);

        session.acceptPilotInput("0123456789abcdef", input(BATTLE, 9, 1, CoopCombatNetCodec.CMD_ACCEL), 5_000L);

        assertNotNull(session.latestPilotInput(PILOT_A),
                "the only client of a 1:1 battle is the partner, whatever the token looks like");
        assertEquals(9, session.latestPilotInput().seq());
    }

    @Test
    void aPilotSwitchFromSomeoneNotFlyingInThisBattleIsDropped() {
        CoopLiveCombatSession session = twoClientAuthority();

        session.enqueueEvent(new CombatEvent(BATTLE, CoopCombatNetCodec.EVT_PILOT_SWITCH,
                1, 0, 0f, 0f, 0f, 0f, 0f, ""), "intruder");
        assertNull(session.pollAuthorityEvent(),
                "a guest that is not a pilot of this battle has no seat to move");

        session.enqueueEvent(new CombatEvent(BATTLE, CoopCombatNetCodec.EVT_PILOT_SWITCH,
                2, 0, 0f, 0f, 0f, 0f, 0f, ""), PILOT_B);
        CombatEvent attributed = session.pollAuthorityEvent();
        assertNotNull(attributed, "a real client's request must reach the authority");
        assertEquals(PILOT_B, attributed.playerId(),
                "and it must be attributed to the client that sent it");

        // A pause is battle-wide, not a seat: it is still honoured from a non-pilot.
        session.enqueueEvent(new CombatEvent(BATTLE, CoopCombatNetCodec.EVT_PAUSE,
                1, 0, 0f, 0f, 0f, 0f, 0f, "intruder"), "intruder");
        assertNotNull(session.pollAuthorityEvent());
    }

    // ---- 2. per-pilot seats and the addressed init ----------------------------------------------

    @Test
    void everyClientGetsItsOwnInitSeatingItsOwnHull() {
        CoopLiveCombatSession session = twoClientAuthority();
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = authority(session, wire);

        FakeShip hullA = new FakeShip("mem-a", 2_000f);
        FakeShip hullB = new FakeShip("mem-b", 1_500f);
        Map<String, Set<String>> members = new LinkedHashMap<>();
        members.put(PILOT_A, Set.of("mem-a"));
        members.put(PILOT_B, Set.of("mem-b"));

        authority.onFrame(engineOf(List.of(hullA.proxy, hullB.proxy)), members, 1_000L);

        List<RecordingTransport.Frame> inits = wire.of(CoopMessages.Type.COMBAT_INIT);
        assertEquals(2, inits.size(), "one INIT per client");
        assertEquals(List.of(PILOT_A, PILOT_B), peersOf(inits),
                "each INIT must be addressed to its own pilot");
        for (RecordingTransport.Frame frame : inits) {
            assertNotNull(frame.peer(), "a two-client INIT must never be broadcast: " + frame.body());
        }

        CombatInit initA = CoopCombatNetCodec.decodeInit(inits.get(0).body());
        CombatInit initB = CoopCombatNetCodec.decodeInit(inits.get(1).body());
        assertEquals(PILOT_A, initA.partnerPlayerId());
        assertEquals(PILOT_B, initB.partnerPlayerId());
        assertEquals(1, initA.initialPilotNetId(), "A flies A's hull (netId 1 in discovery order)");
        assertEquals(2, initB.initialPilotNetId(), "B flies B's hull, never A's");
        assertEquals(Map.of(PILOT_A, 1, PILOT_B, 2), session.pilots());
        assertEquals(PILOT_A, ((CoopRemotePilotShipAI) hullA.attachedAi).playerId());
        assertEquals(PILOT_B, ((CoopRemotePilotShipAI) hullB.attachedAi).playerId());

        // The pre-R5 single seat still reports the partner, so nothing that read it drifts.
        assertEquals(1, session.pilotedShipNetId());

        // The world stream is one shared broadcast, not one copy per pilot: two clients must not
        // double the bandwidth of every ship state, armor delta and projectile frame.
        List<String> statePeers = wire.peersOf(CoopMessages.Type.COMBAT_STATE);
        assertFalse(statePeers.isEmpty(), "the state stream must still flow");
        for (String peer : statePeers) {
            assertNull(peer, "ship states are broadcast, not duplicated per client");
        }
    }

    @Test
    void authorityRegistersDiscoveredOwnershipWithTheSession() {
        CoopLiveCombatSession session = twoClientAuthority();
        CoopLiveCombatAuthority authority = authority(session, new RecordingTransport());
        FakeShip hullA = new FakeShip("mem-a", 2_000f);
        FakeShip hullB = new FakeShip("mem-b", 1_500f);
        Map<String, Set<String>> members = new LinkedHashMap<>();
        members.put(PILOT_A, Set.of("mem-a"));
        members.put(PILOT_B, Set.of("mem-b"));

        authority.onFrame(engineOf(List.of(hullA.proxy, hullB.proxy)), members, 1_000L);

        assertEquals(Set.of(1), session.ownedShipNetIds(PILOT_A),
                "the authority's discovery is what tells the input gate whose hull is whose");
        assertEquals(Set.of(2), session.ownedShipNetIds(PILOT_B));

        // No manual registration here: the drop comes from discovery alone.
        session.acceptPilotInput(PILOT_B, input(BATTLE, 1, 1, CoopCombatNetCodec.CMD_ACCEL), 2_000L);
        assertNull(session.latestPilotInput(PILOT_B), "B cannot steer A's discovered hull");
        session.acceptPilotInput(PILOT_B, input(BATTLE, 2, 2, CoopCombatNetCodec.CMD_ACCEL), 2_010L);
        assertEquals(2, session.latestPilotInput(PILOT_B).seq());
    }

    @Test
    void eachClientIsToldAboutItsOwnSeatWithItsOwnSwitch() {
        CoopLiveCombatSession session = twoClientAuthority();
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = authority(session, wire);

        // The arena can start before the mirror fleets stream in: first frame has no ships.
        Map<String, Set<String>> members = new LinkedHashMap<>();
        members.put(PILOT_A, Set.of("mem-a"));
        members.put(PILOT_B, Set.of("mem-b"));
        authority.onFrame(engineOf(List.of()), members, 1_000L);
        assertEquals(0, CoopCombatNetCodec.decodeInit(
                        wire.of(CoopMessages.Type.COMBAT_INIT).get(0).body()).initialPilotNetId(),
                "no hulls yet means no seat yet");

        FakeShip hullA = new FakeShip("mem-a", 2_000f);
        FakeShip hullB = new FakeShip("mem-b", 1_500f);
        authority.onFrame(engineOf(List.of(hullA.proxy, hullB.proxy)), members, 1_100L);

        List<CombatEvent> switches = pilotSwitches(wire);
        assertEquals(2, switches.size(), "one addressed seat for each client: " + switches);
        assertEquals(PILOT_A, switches.get(0).playerId());
        assertEquals(1, switches.get(0).argInt1());
        assertEquals(PILOT_B, switches.get(1).playerId());
        assertEquals(2, switches.get(1).argInt1());
        assertTrue(wire.peersOf(CoopMessages.Type.COMBAT_EVENT).containsAll(List.of(PILOT_A, PILOT_B)),
                "each switch must be unicast to its pilot: " + wire.peersOf(CoopMessages.Type.COMBAT_EVENT));
    }

    @Test
    void onePilotsInputNeverMovesAnotherPilotsShip() {
        CoopLiveCombatSession session = twoClientAuthority();
        session.addOwnedShipNetId(PILOT_A, 1);
        session.addOwnedShipNetId(PILOT_B, 2);

        FakeShip hullA = new FakeShip("mem-a", 2_000f);
        FakeShip hullB = new FakeShip("mem-b", 1_500f);
        CoopRemotePilotShipAI aiA = new CoopRemotePilotShipAI(
                hullA.proxy, 1, PILOT_A, session, () -> 1_000L);
        CoopRemotePilotShipAI aiB = new CoopRemotePilotShipAI(
                hullB.proxy, 2, PILOT_B, session, () -> 1_000L);

        session.acceptPilotInput(PILOT_A, input(BATTLE, 5, 1, CoopCombatNetCodec.CMD_ACCEL), 1_100L);
        aiA.advance(1f / 60f);
        aiB.advance(1f / 60f);

        assertOnly("ACCELERATE", hullA.commands, "A's own packet drives A's ship");
        assertTrue(hullB.commands.isEmpty(), "A's packet must not touch B's ship: " + hullB.commands);

        session.acceptPilotInput(PILOT_B, input(BATTLE, 1, 2, CoopCombatNetCodec.CMD_TURN_RIGHT), 1_120L);
        aiA.advance(1f / 60f);
        aiB.advance(1f / 60f);

        assertOnly("TURN_RIGHT", hullB.commands, "B's packet drives B's ship");
        assertOnly("ACCELERATE", hullA.commands, "and leaves A's ship on A's last packet");
    }

    /** Every recorded command is {@code expected}: the AI is level-triggered, so repeats are fine. */
    private static void assertOnly(String expected, List<String> commands, String message) {
        assertFalse(commands.isEmpty(), message + " (no command was given at all)");
        for (String command : commands) {
            assertEquals(expected, command, message + ": " + commands);
        }
    }

    @Test
    void eachPilotsTimeoutIsItsOwn() {
        CoopLiveCombatSession session = twoClientAuthority();
        session.addOwnedShipNetId(PILOT_A, 1);
        session.addOwnedShipNetId(PILOT_B, 2);

        long[] clock = {10_000L};
        FakeShip hullA = new FakeShip("mem-a", 2_000f);
        FakeShip hullB = new FakeShip("mem-b", 1_500f);
        CoopRemotePilotShipAI aiA = new CoopRemotePilotShipAI(
                hullA.proxy, 1, PILOT_A, session, () -> clock[0]);
        CoopRemotePilotShipAI aiB = new CoopRemotePilotShipAI(
                hullB.proxy, 2, PILOT_B, session, () -> clock[0]);

        session.acceptPilotInput(PILOT_A, input(BATTLE, 1, 1, CoopCombatNetCodec.CMD_ACCEL), 10_100L);
        session.acceptPilotInput(PILOT_B, input(BATTLE, 1, 2, CoopCombatNetCodec.CMD_ACCEL), 10_100L);

        // A goes silent; B keeps sending. Frames arrive every 100 ms of wall clock, so a >500 ms gap
        // is never mistaken for a pause menu.
        long timeoutAt = 10_100L + CoopRemotePilotShipAI.INPUT_TIMEOUT_MILLIS + 200L;
        int bSeq = 1;
        for (long now = 10_200L; now <= timeoutAt; now += 100L) {
            clock[0] = now;
            if ((now - 10_100L) % 200L == 0L) {
                session.acceptPilotInput(PILOT_B,
                        input(BATTLE, ++bSeq, 2, CoopCombatNetCodec.CMD_ACCEL), now);
            }
            aiA.advance(1f / 60f);
            aiB.advance(1f / 60f);
        }

        assertTrue(aiA.isFallbackTriggered(),
                "A's silence must time out A's ship after " + CoopRemotePilotShipAI.INPUT_TIMEOUT_MILLIS + " ms");
        assertEquals(0, hullA.resetAiCalls,
                "a short silence only makes the hull coast; the AI hand-off is not immediate");
        // Long silence: now the hull really goes to vanilla AI, once.
        for (long now = timeoutAt + 100L;
             now <= 10_100L + CoopRemotePilotShipAI.VANILLA_AI_HANDOFF_MILLIS + 300L; now += 100L) {
            clock[0] = now;
            if ((now - 10_100L) % 200L == 0L) {
                session.acceptPilotInput(PILOT_B,
                        input(BATTLE, ++bSeq, 2, CoopCombatNetCodec.CMD_ACCEL), now);
            }
            aiA.advance(1f / 60f);
            aiB.advance(1f / 60f);
        }
        assertEquals(1, hullA.resetAiCalls, "A's hull goes back to the vanilla AI exactly once");
        assertFalse(aiB.isFallbackTriggered(), "B never stopped sending and must not time out");
        assertTrue(hullB.commands.contains("ACCELERATE"),
                "B's ship keeps flying on B's live stream: " + hullB.commands);
    }

    @Test
    void aPilotJoiningAfterTheArenaOpenedGetsItsOwnLateInit() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForClient(PILOT_A, "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = authority(session, wire);

        FakeShip hullA = new FakeShip("mem-a", 2_000f);
        Map<String, Set<String>> members = new LinkedHashMap<>();
        members.put(PILOT_A, Set.of("mem-a"));
        authority.onFrame(engineOf(List.of(hullA.proxy)), members, 1_000L);
        assertEquals(1, wire.of(CoopMessages.Type.COMBAT_INIT).size());

        // B joins the running battle: it needs an INIT of its own to open an arena at all.
        session.armAuthorityForClient(PILOT_B, "Bob");
        FakeShip hullB = new FakeShip("mem-b", 1_500f);
        members.put(PILOT_B, Set.of("mem-b"));
        authority.onFrame(engineOf(List.of(hullA.proxy, hullB.proxy)), members, 1_100L);

        List<RecordingTransport.Frame> inits = wire.of(CoopMessages.Type.COMBAT_INIT);
        assertEquals(2, inits.size(), "one late init, and no repeat for the pilot already seated");
        RecordingTransport.Frame late = inits.get(1);
        assertEquals(PILOT_B, late.peer(), "the late init is unicast to the pilot that joined");
        CombatInit lateInit = CoopCombatNetCodec.decodeInit(late.body());
        assertNotNull(lateInit);
        assertEquals(PILOT_B, lateInit.partnerPlayerId());
        assertEquals(2, lateInit.initialPilotNetId(), "and it names B's own hull");
        assertEquals(Map.of(PILOT_A, 1, PILOT_B, 2), session.pilots());
    }

    // ---- 3. client side: only my switch, only my init -------------------------------------------

    @Test
    void clientAppliesOnlyPilotSwitchesAddressedToIt() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", PILOT_A, 1, List.of()), "host-player");
        assertEquals(PILOT_A, session.localPlayerId(), "the INIT names the pilot this client is");
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, new NoopTransport(), "Alex");

        // Addressed to B: not ours, must change nothing.
        assertFalse(applyEvent(client, session, switchTo(2, PILOT_B)));
        assertEquals(1, session.pilotedShipNetId(),
                "another pilot's switch must not move our seat");

        // Addressed to us, and the pre-R5 unaddressed form, both apply.
        assertFalse(applyEvent(client, session, switchTo(5, PILOT_A)));
        assertEquals(5, session.pilotedShipNetId());
        assertFalse(applyEvent(client, session, switchTo(8, "")));
        assertEquals(8, session.pilotedShipNetId());
    }

    @Test
    void aClientWithoutItsOwnIdYetStillAcceptsUnaddressedFrames() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "", 4, List.of()), "host-player");
        assertEquals("", session.localPlayerId());
        assertTrue(session.targetsLocalPlayer(""));
        assertTrue(session.targetsLocalPlayer("anyone"),
                "no identity yet: guessing \"not mine\" would freeze the arena");
    }

    // ---- 4. one pilot leaves, the other keeps flying --------------------------------------------

    @Test
    void leavingPilotSurrendersItsSeatAndTheOtherKeepsFlying() {
        CoopLiveCombatSession session = twoClientAuthority();
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = authority(session, wire);

        FakeShip hullA = new FakeShip("mem-a", 2_000f);
        FakeShip firstB = new FakeShip("mem-b1", 1_500f);
        FakeShip backupB = new FakeShip("mem-b2", 1_800f);
        Map<String, Set<String>> members = new LinkedHashMap<>();
        members.put(PILOT_A, Set.of("mem-a"));
        members.put(PILOT_B, Set.of("mem-b1", "mem-b2"));
        List<ShipAPI> ships = List.of(hullA.proxy, firstB.proxy, backupB.proxy);

        authority.onFrame(engineOf(ships), members, 1_000L);
        assertEquals(Map.of(PILOT_A, 1, PILOT_B, 3), session.pilots());
        assertEquals(PILOT_B, ((CoopRemotePilotShipAI) backupB.attachedAi).playerId());

        // B loses its piloted hull while both pilots are still here: the re-seat is addressed to B
        // only, so A's HUD is never told about a ship that is not A's.
        backupB.alive = false;
        authority.onFrame(engineOf(ships), members, 1_100L);
        RecordingTransport.Frame bSwitch = lastSwitchFrame(wire);
        assertNotNull(bSwitch);
        assertEquals(PILOT_B, bSwitch.peer(), "the re-seat goes to B alone: " + bSwitch.body());
        assertEquals(PILOT_B, CoopCombatNetCodec.decodeEvent(bSwitch.body()).playerId());
        assertEquals(2, CoopCombatNetCodec.decodeEvent(bSwitch.body()).argInt1());
        assertNotNull(firstB.attachedAi);
        Object bAiAfterReseat = firstB.attachedAi;

        // A leaves the session.
        session.removeClient(PILOT_A);
        assertEquals(Map.of(PILOT_B, 2), session.pilots(),
                "the departed pilot keeps no seat; the other one keeps exactly its own");

        int framesBefore = wire.frames.size();
        authority.onFrame(engineOf(ships), members, 1_200L);
        assertTrue(hullA.resetAiCalls >= 1, "A's ship goes back to the vanilla AI");
        assertSame(bAiAfterReseat, firstB.attachedAi, "B's seat and AI are untouched by A leaving");
        assertTrue(wire.frames.size() > framesBefore, "the world stream keeps flowing after A left");
        assertEquals(Set.of(PILOT_B), session.pilots().keySet());
    }

    // ---- 5. the 1:1 wire, byte for byte ----------------------------------------------------------

    @Test
    void oneClientStillProducesTheExactPreR5Wire() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForClient("guest-1", "Alice");
        session.beginAuthorityBattle("battle-1");
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = authority(session, wire);

        FakeShip partnerHull = new FakeShip("mem-p", 3_000f);
        FakeShip partnerBackup = new FakeShip("mem-p2", 2_000f);
        FakeShip ownerHull = new FakeShip("mem-owner", 4_000f);

        authority.onFrame(engineOf(List.of(partnerHull.proxy, partnerBackup.proxy, ownerHull.proxy)),
                Set.of("mem-p", "mem-p2"), 1_000L);

        List<RecordingTransport.Frame> inits = wire.of(CoopMessages.Type.COMBAT_INIT);
        assertEquals(1, inits.size());
        assertNull(inits.get(0).peer(), "the 1:1 INIT stays unaddressed, as it always was");
        assertEquals("CI|battle-1|18000|16000|Host|guest-1|1", inits.get(0).body(),
                "the pre-R5 INIT body, byte for byte");

        // The partner's biggest hull dies: the switch frame must be the old 11-field body.
        partnerHull.alive = false;
        authority.onFrame(engineOf(List.of(partnerHull.proxy, partnerBackup.proxy, ownerHull.proxy)),
                Set.of("mem-p", "mem-p2"), 1_100L);

        List<CombatEvent> switches = pilotSwitches(wire);
        assertEquals(1, switches.size());
        assertEquals("", switches.get(0).playerId(), "no player field on 1:1 traffic");
        RecordingTransport.Frame switchFrame = lastSwitchFrame(wire);
        assertNotNull(switchFrame);
        assertNull(switchFrame.peer(), "and no addressee: the old broadcast send");
        assertEquals("CE|battle-1|PILOT_SWITCH|2|0|0|0|0|0|0|", switchFrame.body(),
                "the pre-R5 event body, byte for byte");
        assertEquals(2, session.pilotedShipNetId());
        assertEquals(Map.of("guest-1", 2), session.pilots());
    }

    @Test
    void pilotSwitchFramesOnlyGrowAFieldWhenTheyCarryAPlayer() {
        CombatEvent plain = new CombatEvent("battle-1", CoopCombatNetCodec.EVT_PILOT_SWITCH,
                3, 0, 0f, 0f, 0f, 0f, 0f, "");
        String legacy = CoopCombatNetCodec.encodeEvent(plain);
        assertEquals("CE|battle-1|PILOT_SWITCH|3|0|0|0|0|0|0|", legacy);
        assertEquals(11, legacy.split("\\|", -1).length, "the pre-R5 event is 11 fields");

        String addressed = CoopCombatNetCodec.encodeEvent(plain.withPlayerId(PILOT_B));
        assertEquals(legacy + "|" + PILOT_B, addressed,
                "the subject player is an appended field, so old frames are untouched");
        CombatEvent decoded = CoopCombatNetCodec.decodeEvent(addressed);
        assertNotNull(decoded);
        assertEquals(PILOT_B, decoded.playerId());
        assertEquals("", CoopCombatNetCodec.decodeEvent(legacy).playerId());
        assertSame(plain, plain.withPlayerId(""), "blank input is a no-op");
        CombatEvent withB = plain.withPlayerId(PILOT_B);
        assertEquals(PILOT_B, withB.playerId());
        assertEquals("", plain.playerId(), "addressing a copy must not mutate the original");
    }

    // ---- plumbing -------------------------------------------------------------------------------

    private static CoopLiveCombatSession twoClientAuthority() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForClient(PILOT_A, "Alice");
        session.armAuthorityForClient(PILOT_B, "Bob");
        session.beginAuthorityBattle(BATTLE);
        return session;
    }

    private static CoopLiveCombatAuthority authority(CoopLiveCombatSession session, RecordingTransport wire) {
        return new CoopLiveCombatAuthority(session, wire, () -> 1_000L, "Host");
    }

    private static PilotInput input(String battleId, int seq, int shipNetId, int mask) {
        return new PilotInput(battleId, seq, shipNetId, mask, 100f, -50f, 0, 0b01);
    }

    private static CombatEvent switchTo(int netId, String playerId) {
        return new CombatEvent(BATTLE, CoopCombatNetCodec.EVT_PILOT_SWITCH,
                netId, 0, 0f, 0f, 0f, 0f, 0f, "", playerId);
    }

    private static boolean applyEvent(CoopLiveCombatClient client, CoopLiveCombatSession session,
                                      CombatEvent event) {
        try {
            Method m = CoopLiveCombatClient.class.getDeclaredMethod(
                    "applyCombatEvent", CombatEngineAPI.class, CombatEvent.class);
            m.setAccessible(true);
            return (Boolean) m.invoke(client, engineOf(List.of()), event);
        } catch (NoSuchMethodException | IllegalAccessException ex) {
            throw new AssertionError(ex);
        } catch (InvocationTargetException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new AssertionError(cause);
        }
    }

    private static List<CombatEvent> pilotSwitches(RecordingTransport wire) {
        List<CombatEvent> out = new ArrayList<>();
        for (RecordingTransport.Frame frame : wire.of(CoopMessages.Type.COMBAT_EVENT)) {
            CombatEvent event = CoopCombatNetCodec.decodeEvent(frame.body());
            if (event != null && CoopCombatNetCodec.EVT_PILOT_SWITCH.equals(event.kind())) {
                out.add(event);
            }
        }
        return out;
    }

    private static RecordingTransport.Frame lastSwitchFrame(RecordingTransport wire) {
        List<RecordingTransport.Frame> frames = wire.of(CoopMessages.Type.COMBAT_EVENT);
        for (int i = frames.size() - 1; i >= 0; i--) {
            CombatEvent event = CoopCombatNetCodec.decodeEvent(frames.get(i).body());
            if (event != null && CoopCombatNetCodec.EVT_PILOT_SWITCH.equals(event.kind())) {
                return frames.get(i);
            }
        }
        return null;
    }

    private static List<String> peersOf(List<RecordingTransport.Frame> frames) {
        List<String> peers = new ArrayList<>();
        for (RecordingTransport.Frame frame : frames) {
            peers.add(frame.peer());
        }
        return peers;
    }

    /** A ship that answers discovery and records what the pilot AI does to it. */
    private static final class FakeShip {
        final String memberId;
        final int owner;
        final float maxHp;
        final ShipAPI proxy;
        final List<String> commands = new ArrayList<>();
        boolean alive = true;
        boolean fighter;
        int resetAiCalls;
        Object attachedAi;

        FakeShip(String memberId, float maxHp) {
            this(0, memberId, maxHp, false);
        }

        FakeShip(int owner, String memberId, float maxHp, boolean fighter) {
            this.memberId = memberId;
            this.owner = owner;
            this.maxHp = maxHp;
            this.fighter = fighter;
            FleetMemberAPI member = (FleetMemberAPI) Proxy.newProxyInstance(
                    CoopLiveCombatMultiPilotTest.class.getClassLoader(),
                    new Class<?>[]{FleetMemberAPI.class},
                    (self, method, args) -> switch (method.getName()) {
                        case "getId" -> memberId;
                        case "toString" -> "member-" + memberId;
                        case "hashCode" -> System.identityHashCode(self);
                        case "equals" -> self == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
            this.proxy = (ShipAPI) Proxy.newProxyInstance(
                    CoopLiveCombatMultiPilotTest.class.getClassLoader(),
                    new Class<?>[]{ShipAPI.class},
                    (self, method, args) -> switch (method.getName()) {
                        case "getFleetMember" -> member;
                        case "getOwner" -> owner;
                        case "isFighter" -> fighter;
                        case "isStationModule" -> false;
                        case "isAlive" -> alive;
                        case "isHulk" -> false;
                        case "isPhased" -> false;
                        case "isRetreating" -> false;
                        case "getHitpoints", "getMaxHitpoints" -> maxHp;
                        case "getCurrentCR" -> 0.7f;
                        case "getName" -> "ISS " + memberId;
                        case "getLocation" -> new Vector2f(0f, 0f);
                        case "getVelocity" -> new Vector2f(0f, 0f);
                        case "getFacing" -> 0f;
                        case "getMouseTarget" -> null;
                        case "giveCommand" -> {
                            commands.add(((ShipCommand) args[0]).name());
                            yield null;
                        }
                        case "resetDefaultAI" -> {
                            resetAiCalls++;
                            yield null;
                        }
                        case "setShipAI" -> {
                            attachedAi = args[0];
                            yield null;
                        }
                        case "toString" -> "ship-" + memberId;
                        case "hashCode" -> System.identityHashCode(self);
                        case "equals" -> self == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
        }
    }

    /** The engine surface {@code onFrame} walks, with no arena behind it. */
    private static CombatEngineAPI engineOf(List<ShipAPI> ships) {
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CoopLiveCombatMultiPilotTest.class.getClassLoader(),
                new Class<?>[]{CombatEngineAPI.class},
                (self, method, args) -> switch (method.getName()) {
                    case "getShips" -> ships;
                    case "getMapWidth" -> 18_000f;
                    case "getMapHeight" -> 16_000f;
                    case "isPaused" -> false;
                    case "getPlayerShip" -> null;
                    case "toString" -> "engine";
                    case "hashCode" -> System.identityHashCode(self);
                    case "equals" -> self == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    /** Records every frame with its addressee, so "addressed" is observable, not assumed. */
    private static final class RecordingTransport implements CoopLiveCombatAuthority.Transport {
        record Frame(CoopMessages.Type type, String body, boolean udp, String peer) {
        }

        final List<Frame> frames = new ArrayList<>();

        @Override
        public void sendTcp(CoopMessages.Type type, String body) {
            frames.add(new Frame(type, body, false, null));
        }

        @Override
        public void sendTcp(String peerId, CoopMessages.Type type, String body) {
            frames.add(new Frame(type, body, false, peerId));
        }

        @Override
        public void sendUdp(CoopMessages.Type type, String body, long nowMillis) {
            frames.add(new Frame(type, body, true, null));
        }

        @Override
        public void sendUdp(String peerId, CoopMessages.Type type, String body, long nowMillis) {
            frames.add(new Frame(type, body, true, peerId));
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

        List<String> peersOf(CoopMessages.Type type) {
            List<String> peers = new ArrayList<>();
            for (Frame frame : frames) {
                if (frame.type() == type) {
                    peers.add(frame.peer());
                }
            }
            return peers;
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
