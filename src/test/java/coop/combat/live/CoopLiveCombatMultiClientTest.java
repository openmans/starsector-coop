package coop.combat.live;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.combat.live.CoopCombatNetCodec.CombatInit;
import coop.combat.live.CoopCombatNetCodec.ShipSpawn;
import coop.net.CoopMessages;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R5-2 M1: the session and the spawn discoverer prepared for N clients without moving the 1:1 wire.
 *
 * <p>Three claims are pinned here:
 * <ul>
 *   <li>{@link CoopLiveCombatSession} remembers every client of a battle and forgets exactly the one
 *       that left, while the single {@code partnerPlayerId}/{@code pilotedShipNetId} pair keeps
 *       working as the 1:1 view;</li>
 *   <li>{@code discoverNewShips} stamps each remote-owned hull with its own player, and the old
 *       single-partner {@code onFrame} still produces the same init/spawn frames it always did;</li>
 *   <li>the addressed transport overloads default to the broadcast seam, so a 1:1 fake needs no
 *       change.</li>
 * </ul>
 */
class CoopLiveCombatMultiClientTest {

    private static final String BATTLE = "battle-n-1";

    // ---- session roster -------------------------------------------------------------------------

    @Test
    void sessionKeepsEveryClientAndDropsOnlyTheOneThatLeft() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        assertEquals(Set.of("guest-1"), session.clients(),
                "arming the 1:1 partner must list exactly that partner");
        assertEquals("guest-1", session.partnerPlayerId(), "the single field is untouched");

        session.beginAuthorityBattle(BATTLE);
        assertTrue(session.addClient("guest-2"));
        assertTrue(session.addClient("guest-3"));
        assertFalse(session.addClient("guest-2"), "a repeated join is not a new participant");
        assertFalse(session.addClient("   "), "a blank id is nobody");
        assertFalse(session.addClient(null));
        assertEquals(List.of("guest-1", "guest-2", "guest-3"),
                new ArrayList<>(session.clients()), "clients stay in registration order");

        assertTrue(session.removeClient("guest-2"));
        assertFalse(session.removeClient("guest-2"), "removing twice changes nothing");
        assertEquals(Set.of("guest-1", "guest-3"), session.clients());
        assertEquals("guest-1", session.partnerPlayerId(),
                "removing another client must not disturb the 1:1 partner field");

        // A snapshot, not a live view: a caller cannot mutate the session's roster by accident.
        assertThrows(UnsupportedOperationException.class, () -> session.clients().add("guest-9"));
    }

    @Test
    void pilotMapFollowsTheSingleSeatAndForgetsTheClientThatLeft() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        session.addClient("guest-2");

        session.setPilotedShipNetId(7);
        assertEquals(7, session.pilotedShipNetId());
        assertEquals(Map.of("guest-1", 7), session.pilots(),
                "the single seat must still register under the partner id");

        session.removeClient("guest-1");
        assertTrue(session.pilots().isEmpty(), "a client that left must not keep a seat");
        assertEquals(7, session.pilotedShipNetId(),
                "removal is a roster change; the 1:1 seat field is the caller's to move");

        // The field keeps working after the roster change, as it did before R5-2.
        session.setPilotedShipNetId(9);
        assertEquals(Map.of("guest-1", 9), session.pilots());
    }

    @Test
    void acceptingClientInitClearsAnyAuthoritySideRoster() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.addClient("guest-2");
        assertEquals(2, session.clients().size());

        session.acceptClientInit(
                new CombatInit(BATTLE, 18000f, 16000f, "Host", "host-player", 4, List.of()),
                "host-player");
        assertEquals(CoopLiveCombatSession.Role.CLIENT, session.role());
        assertTrue(session.clients().isEmpty(),
                "a client serves no clients of its own; a stale authority roster would lie");
        assertEquals("host-player", session.partnerPlayerId());
    }

    // ---- per-player ship ownership --------------------------------------------------------------

    @Test
    void discoveryStampsEachOwnersShipWithItsOwner() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("pilot-a", "Alice");
        session.beginAuthorityBattle(BATTLE);
        session.addClient("pilot-b");
        CoopLiveCombatAuthority authority = newAuthority(session, new NoopTransport());

        List<ShipAPI> ships = List.of(
                ship(0, "mem-a", 2_000f),
                ship(0, "mem-b", 1_500f),
                ship(0, "mem-owner", 3_000f));

        Map<String, Set<String>> memberIdsByPlayer = new LinkedHashMap<>();
        memberIdsByPlayer.put("pilot-a", Set.of("mem-a"));
        memberIdsByPlayer.put("pilot-b", Set.of("mem-b"));

        List<ShipSpawn> spawns = authority.discoverNewShips(BATTLE, ships, memberIdsByPlayer);

        assertEquals(3, spawns.size());
        assertEquals("pilot-a", spawns.get(0).ownerPlayerId(),
                "a hull listed by pilot A's fleet belongs to pilot A");
        assertEquals("pilot-b", spawns.get(1).ownerPlayerId(),
                "a hull listed by pilot B's fleet belongs to pilot B");
        assertEquals("", spawns.get(2).ownerPlayerId(),
                "the fight owner's own hull belongs to nobody remote");
    }

    @Test
    void discoveryWithoutOwnersLeavesEveryOwnerEmpty() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        CoopLiveCombatAuthority authority = newAuthority(session, new NoopTransport());

        List<ShipSpawn> spawns = authority.discoverNewShips(
                BATTLE, List.of(ship(0, "mem-a", 2_000f)), Map.of());

        assertEquals(1, spawns.size());
        assertEquals("", spawns.get(0).ownerPlayerId(),
                "no owner map is the same as the old empty partner set: no remote owners");
    }

    @Test
    void discoveryIgnoresAForeignOwnersHullAndAFighter() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("pilot-a", "Alice");
        session.beginAuthorityBattle(BATTLE);
        CoopLiveCombatAuthority authority = newAuthority(session, new NoopTransport());

        List<ShipSpawn> spawns = authority.discoverNewShips(BATTLE, List.of(
                        ship(1, "mem-enemy", 2_000f),
                        ship(0, "mem-a", 1_500f, true)),
                Map.of("pilot-a", Set.of("mem-enemy", "mem-a")));

        assertEquals("", spawns.get(0).ownerPlayerId(), "an enemy hull is never a remote player's");
        assertEquals("", spawns.get(1).ownerPlayerId(), "a fighter/wing is never a remote player's");
    }

    // ---- the authority's spawn gate -------------------------------------------------------------

    @org.junit.jupiter.api.BeforeEach
    void resetSpawnGate() {
        coop.combat.CoopAuthoritySpawnGate.instance().reset();
    }

    @Test
    void aSecondShipOfOneFleetMemberIsNeverAnnounced() {
        // The reported phantom: the authority's engine holds two ships of the same fleet member
        // (a second deploy of the same mirror hull) and both were streamed under their own netIds, so
        // the client built two puppets. Only the first may reach the wire.
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        CoopLiveCombatAuthority authority = newAuthority(session, new NoopTransport());

        ShipAPI real = ship(0, "mem-a", 2_000f);
        ShipAPI twin = ship(0, "mem-a", 2_000f);

        assertEquals(1, authority.discoverNewShips(BATTLE, List.of(real, twin), Map.of()).size(),
                "one fleet member, one COMBAT_SPAWN");
        assertEquals(1, coop.combat.CoopAuthoritySpawnGate.instance().refusedCount());

        // A later frame that only holds the twin still gets no netId: it is the same hull.
        assertEquals(0, authority.discoverNewShips(BATTLE, List.of(twin), Map.of()).size(),
                "the refused copy is never announced, however many frames it lives through");
    }

    @Test
    void aRefusedCopyDoesNotHideTheRestOfTheFleet() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        CoopLiveCombatAuthority authority = newAuthority(session, new NoopTransport());

        List<ShipSpawn> spawns = authority.discoverNewShips(BATTLE, List.of(
                ship(0, "mem-a", 2_000f),
                ship(0, "mem-a", 2_000f),
                ship(0, "mem-b", 1_500f),
                ship(0, "mem-c", 1_000f)), Map.of());

        assertEquals(3, spawns.size(), "the duplicate is dropped, its neighbours are streamed");
        assertEquals("mem-a", spawns.get(0).fleetMemberId());
        assertEquals("mem-b", spawns.get(1).fleetMemberId());
        assertEquals("mem-c", spawns.get(2).fleetMemberId());
    }

    @Test
    void fightersSharingTheirParentsMemberIdAreStillAnnounced() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        CoopLiveCombatAuthority authority = newAuthority(session, new NoopTransport());

        List<ShipSpawn> spawns = authority.discoverNewShips(BATTLE, List.of(
                ship(0, "mem-carrier", 3_000f),
                ship(0, "mem-carrier", 200f, true),
                ship(0, "mem-carrier", 200f, true)), Map.of());

        assertEquals(3, spawns.size(), "a wing and a replacement wing are new ships, not duplicates");
        assertEquals(0, coop.combat.CoopAuthoritySpawnGate.instance().refusedCount());
    }

    @Test
    void theAuditLineFollowsTheStreamedHulls() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        CoopLiveCombatAuthority authority = newAuthority(session, new NoopTransport());

        authority.discoverNewShips(BATTLE, List.of(
                ship(0, "mem-a", 2_000f),
                ship(0, "mem-a", 2_000f),
                ship(1, "mem-enemy", 1_500f)), Map.of());

        String audit = coop.combat.CoopAuthoritySpawnGate.instance().auditLine();
        assertTrue(audit.contains("spawned=2"), audit);
        assertTrue(audit.contains("uniqueMembers=2"), audit);
        assertTrue(audit.contains("refused=1"), audit);
    }

    @Test
    void twoBattlesOnOneMachineDoNotShareTheSpawnGate() {
        // R13: one player in an arena, another in a simulation in another system - same machine, same
        // static gate, two battle ids. Neither battle may see, refuse or lose the other's hulls, and
        // one ending must not wipe the other's table.
        String simulation = "battle-sim-2";
        CoopLiveCombatSession arenaSession = new CoopLiveCombatSession();
        arenaSession.armAuthorityForPartner("guest-1", "Alice");
        arenaSession.beginAuthorityBattle(BATTLE);
        CoopLiveCombatAuthority arenaAuthority = newAuthority(arenaSession, new NoopTransport());

        CoopLiveCombatSession simSession = new CoopLiveCombatSession();
        simSession.armAuthorityForPartner("guest-2", "Bob");
        simSession.beginAuthorityBattle(simulation);
        CoopLiveCombatAuthority simAuthority = newAuthority(simSession, new NoopTransport());

        assertEquals(1, arenaAuthority.discoverNewShips(BATTLE,
                List.of(ship(0, "mem-a", 2_000f)), Map.of()).size());
        assertEquals(1, simAuthority.discoverNewShips(simulation,
                List.of(ship(0, "mem-a", 2_000f)), Map.of()).size(),
                "the same fleet member in another battle is another hull");

        coop.combat.CoopAuthoritySpawnGate gate = coop.combat.CoopAuthoritySpawnGate.instance();
        assertEquals(1, gate.liveCount(BATTLE));
        assertEquals(1, gate.liveCount(simulation));
        assertEquals(0, gate.refusedCount(simulation));

        // The arena ends; the simulation is still flying.
        arenaAuthority.resetState();
        assertEquals(0, gate.liveCount(BATTLE), "the closed battle releases its table");
        assertEquals(1, gate.liveCount(simulation), "and the running one keeps its own");

        assertEquals(1, simAuthority.discoverNewShips(simulation,
                List.of(ship(0, "mem-b", 1_500f)), Map.of()).size(),
                "a new hull is still admitted after the other battle closed");

        // Leave the shared gate as the rest of the class expects it: no battle of ours still open.
        gate.close(simulation);
        gate.close(BATTLE);
        assertFalse(gate.battleIds().contains(simulation));
        assertFalse(gate.battleIds().contains(BATTLE));
    }

    // ---- the 1:1 frame path is still the same ---------------------------------------------------

    @Test
    void legacySinglePartnerFrameLeavesTheOneToOneWireUntouched() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority = newAuthority(session, wire);

        ShipAPI partnerHull = ship(0, "mem-p", 3_000f);
        ShipAPI ownerHull = ship(0, "mem-owner", 4_000f);

        authority.onFrame(engineOf(List.of(partnerHull, ownerHull)), Set.of("mem-p"), 1_000L);

        // The init still goes out first, names the partner and seats the partner's biggest hull.
        assertFalse(wire.frames.isEmpty());
        RecordingTransport.Frame initFrame = wire.frames.get(0);
        assertEquals(CoopMessages.Type.COMBAT_INIT, initFrame.type());
        CombatInit init = CoopCombatNetCodec.decodeInit(initFrame.body());
        assertNotNull(init);
        assertEquals(BATTLE, init.battleId());
        assertEquals("guest-1", init.partnerPlayerId());
        assertEquals(1, init.initialPilotNetId(), "netId 1 is the partner hull in discovery order");
        assertEquals(Map.of("guest-1", 1), session.pilots(),
                "the 1:1 seat still lands in the pilot map");

        List<RecordingTransport.Frame> spawnFrames = wire.of(CoopMessages.Type.COMBAT_SPAWN);
        assertEquals(2, spawnFrames.size());
        ShipSpawn partnerSpawn = CoopCombatNetCodec.decodeSpawn(spawnFrames.get(0).body());
        ShipSpawn ownerSpawn = CoopCombatNetCodec.decodeSpawn(spawnFrames.get(1).body());
        assertEquals("guest-1", partnerSpawn.ownerPlayerId());
        assertEquals("", ownerSpawn.ownerPlayerId());
        assertEquals("mem-p", partnerSpawn.fleetMemberId());
    }

    // ---- plumbing -------------------------------------------------------------------------------

    private static CoopLiveCombatAuthority newAuthority(CoopLiveCombatSession session,
                                                        CoopLiveCombatAuthority.Transport transport) {
        return new CoopLiveCombatAuthority(session, transport, () -> 1_000L, "Host");
    }

    private static ShipAPI ship(int owner, String memberId, float maxHp) {
        return ship(owner, memberId, maxHp, false);
    }

    /** A {@link ShipAPI} proxy answering only what ship discovery reads. */
    private static ShipAPI ship(int owner, String memberId, float maxHp, boolean fighter) {
        FleetMemberAPI member = (FleetMemberAPI) Proxy.newProxyInstance(
                CoopLiveCombatMultiClientTest.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> memberId;
                    case "toString" -> "member-" + memberId;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        return (ShipAPI) Proxy.newProxyInstance(
                CoopLiveCombatMultiClientTest.class.getClassLoader(),
                new Class<?>[]{ShipAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleetMember" -> member;
                    case "getOwner" -> owner;
                    case "isFighter" -> fighter;
                    case "isStationModule" -> false;
                    case "isAlive" -> true;
                    case "isHulk" -> false;
                    case "isRetreating" -> false;
                    case "getHitpoints", "getMaxHitpoints" -> maxHp;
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
                CoopLiveCombatMultiClientTest.class.getClassLoader(),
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

    /** Records the wire exactly as the authority hands it over; only the 1:1 methods exist. */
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
