package coop.fleet;

import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberStatusAPI;
import com.fs.starfarer.api.fleet.RepairTrackerAPI;
import coop.net.CoopConnectionRole;
import coop.net.CoopMessages;
import coop.net.CoopStreamClock;
import coop.presence.CoopPresenceRegistry;
import coop.util.CoopLog;
import coop.session.CoopSessionState;
import coop.testing.ProxyDefaults;
import coop.testing.RecordingNetService;
import coop.testing.TestSessions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.vector.Vector2f;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3 transport wiring: {@code NPC_FLEET_SET} carries an <b>increment</b> when the change since the
 * last frame is smaller than the whole cell, and the whole set on every case the increment cannot
 * describe — the first send of a cell, a cell change, a forced resend, a diff no smaller than the
 * set, and a peer that has not completed this build's handshake.
 *
 * <p>Every assertion here is on the wire or on the log line, not on an internal flag: the acceptance
 * criterion is a smaller frame that still reconciles, and a fallback that says why in one line.
 *
 * <p>The engine is the same narrow proxy stub the replicator's other tests use — two systems, a
 * handful of one-ship fleets whose location, transponder, health and tooltip line a test can move.
 */
class CoopNpcCellDeltaSendTest {

    private final List<String> sent = new ArrayList<>();

    @AfterEach
    void clearPresence() {
        CoopPresenceRegistry.clear();
        CoopGuestMirrorHandle.clear();
    }

    @BeforeEach
    void clearLogRing() {
        // The delta and fallback lines are INFO, and the shipped log4j level filters INFO out of the
        // test appender, so assertions read CoopLog's own ring — the same text a player's log holds.
        CoopLog.clearRecent();
    }

    /** The lines logged through {@link CoopLog} whose text contains {@code needle}. */
    private static List<String> logged(String needle) {
        List<String> matches = new ArrayList<>();
        for (CoopLog.RecentLine line : CoopLog.recent(400)) {
            if (line.message().contains(needle)) {
                matches.add(line.message());
            }
        }
        return matches;
    }

    // ---- the required behaviours ------------------------------------------------------------

    @Test
    void theFirstSendOfACellIsTheWholeSet() {
        World world = new World();
        world.add("alpha");
        world.add("beta");
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopNpcFleetReplicator replicator = replicator(service, TestSessions.activeHostSession());

        replicator.sendSetIfChanged(world.sector, 0L);

        assertEquals(1, service.sent.size(), "the first frame of a cell is always a whole set");
        CoopNpcFleetSetSnapshot frame = decodeSet(service.sent.get(0));
        assertFalse(frame.hasDelta(), "nothing has been sent before, so there is nothing to diff against");
        assertEquals(List.of("alpha", "beta"), ids(frame));
        assertEquals(Set.of("corvus"), frame.scope());
        assertEquals(1, logged("Coop NPC cell full cell=corvus reason=" + CoopNpcCellDelta.REASON_FIRST)
                .size(), "one line per fallback, naming the reason");
        assertTrue(logged("Coop NPC cell delta").isEmpty(), "a whole set is not a delta");
    }

    @Test
    void anUnchangedCellSendsNothing() {
        World world = new World();
        world.add("alpha");
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopNpcFleetReplicator replicator = replicator(service, TestSessions.activeHostSession());

        replicator.sendSetIfChanged(world.sector, 0L);
        replicator.sendSetIfChanged(world.sector, 1_000L);
        replicator.sendSetIfChanged(world.sector, 2_000L);

        assertEquals(1, service.sent.size(), "an unchanged cell must not put anything on the wire");
    }

    @Test
    void oneArrivalRidesAnIncrement() {
        World world = new World();
        world.add("alpha");
        world.add("beta");
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopNpcFleetReplicator replicator = replicator(service, TestSessions.activeHostSession());

        replicator.sendSetIfChanged(world.sector, 0L);
        String fullBody = CoopMessages.requiredPayloadString(service.sent.get(0), "set");
        world.add("gamma");
        replicator.sendSetIfChanged(world.sector, 1_000L);

        assertEquals(2, service.sent.size());
        CoopNpcFleetSetSnapshot frame = decodeSet(service.sent.get(1));
        assertTrue(frame.hasDelta(), "one new fleet in a populated cell is an increment");
        assertEquals(List.of("gamma"), ids(frame), "only what arrived carries a body");
        assertTrue(frame.delta().removed().isEmpty());
        assertTrue(CoopMessages.requiredPayloadString(service.sent.get(1), "set").length() < fullBody.length(),
                "the increment has to be smaller than the set it replaced, or there is no point");
        assertEquals(1, logged("Coop NPC cell delta cell=corvus added=1 removed=0").size(),
                "one line per delta send naming the cell and both counts");
    }

    @Test
    void oneDepartureRidesAnIncrement() {
        World world = new World();
        world.add("alpha");
        world.add("beta");
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopNpcFleetReplicator replicator = replicator(service, TestSessions.activeHostSession());

        replicator.sendSetIfChanged(world.sector, 0L);
        world.despawn("beta");
        replicator.sendSetIfChanged(world.sector, 1_000L);

        assertEquals(2, service.sent.size());
        CoopNpcFleetSetSnapshot frame = decodeSet(service.sent.get(1));
        assertTrue(frame.hasDelta(), "a departure from a populated cell is an increment");
        assertTrue(frame.fleets().isEmpty(), "a departure carries no body at all");
        assertEquals(List.of("beta"), frame.delta().removed(), "the id to drop rides the group");
        assertEquals(1, logged("Coop NPC cell delta cell=corvus added=0 removed=1").size());
    }

    @Test
    void aCellChangeSendsTheWholeSetAgain() {
        World world = new World();
        world.add("alpha");
        world.add("beta");
        world.add("magec-fleet").location = "magec";
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopNpcFleetReplicator replicator = replicator(service, TestSessions.activeHostSession());

        replicator.sendSetIfChanged(world.sector, 0L);
        assertEquals(Set.of("corvus"), decodeSet(service.sent.get(0)).scope());

        world.playerLocation = "magec";
        replicator.sendSetIfChanged(world.sector, 1_000L);

        assertEquals(2, service.sent.size());
        CoopNpcFleetSetSnapshot frame = decodeSet(service.sent.get(1));
        assertFalse(frame.hasDelta(), "a frame that now speaks for another cell cannot be an increment");
        assertEquals(Set.of("magec"), frame.scope());
        assertEquals(List.of("magec-fleet"), ids(frame));
        assertEquals(1, logged("Coop NPC cell full cell=magec reason=" + CoopNpcCellDelta.REASON_CELL)
                .size(), "the fallback says cell-change");
    }

    // ---- the increment must never drop a change the set would have carried -----------------------

    @Test
    void aFleetWhoseContentMovedIsResentInTheIncrement() {
        // Transponder state is in the set's structural hash and is carried by nothing else, so a
        // toggle is a body change on an id that did not move. A diff over ids alone would drop it.
        World world = new World();
        world.add("alpha");
        world.add("beta");
        world.add("gamma");
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopNpcFleetReplicator replicator = replicator(service, TestSessions.activeHostSession());

        replicator.sendSetIfChanged(world.sector, 0L);
        world.mob("beta").transponder = false;
        replicator.sendSetIfChanged(world.sector, 1_000L);

        assertEquals(2, service.sent.size());
        CoopNpcFleetSetSnapshot frame = decodeSet(service.sent.get(1));
        assertTrue(frame.hasDelta());
        assertEquals(List.of("beta"), ids(frame), "the changed fleet rides the increment with its body");
        assertFalse(frame.fleets().get(0).transponderOn(), "and the body is the new state");
        assertTrue(frame.delta().removed().isEmpty());
    }

    @Test
    void aForcedResendIsStillAWholeSet() {
        // forceResendSet is the guest's post-battle freeze release: the guest waits for a set whose
        // payload it can reconcile from scratch, so it may never be answered with an increment.
        World world = new World();
        world.add("alpha");
        world.add("beta");
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopNpcFleetReplicator replicator = replicator(service, TestSessions.activeHostSession());

        replicator.sendSetIfChanged(world.sector, 0L);
        CoopLog.clearRecent();
        replicator.forceResendSet();
        replicator.sendSetIfChanged(world.sector, 1_000L);

        assertEquals(2, service.sent.size());
        CoopNpcFleetSetSnapshot frame = decodeSet(service.sent.get(1));
        assertFalse(frame.hasDelta(), "a forced resend carries the whole set");
        assertEquals(List.of("alpha", "beta"), ids(frame));
        assertEquals(1, logged("Coop NPC cell full cell=corvus reason=" + CoopNpcCellDelta.REASON_FIRST)
                .size(), "the base was dropped, so the reason is that there is nothing to diff against");
    }

    @Test
    void anIncrementThatWouldNotBeSmallerIsAWholeSet() {
        World world = new World();
        world.add("alpha");
        world.add("beta");
        world.add("gamma");
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopNpcFleetReplicator replicator = replicator(service, TestSessions.activeHostSession());

        replicator.sendSetIfChanged(world.sector, 0L);
        world.mob("alpha").transponder = false;
        world.mob("beta").transponder = false;
        world.mob("gamma").transponder = false;
        replicator.sendSetIfChanged(world.sector, 1_000L);

        assertEquals(2, service.sent.size());
        CoopNpcFleetSetSnapshot frame = decodeSet(service.sent.get(1));
        assertFalse(frame.hasDelta(), "an increment carrying every body is the set plus a group line");
        assertEquals(List.of("alpha", "beta", "gamma"), ids(frame));
        assertEquals(1, logged("Coop NPC cell full cell=corvus reason=" + CoopNpcCellDelta.REASON_LARGER)
                .size());
    }

    @Test
    void aPeerWithoutThisBuildsHandshakeGetsWholeSets() {
        // Wire compatibility, enforced rather than documented: an increment is only ever addressed to
        // a peer that completed this build's handshake, which is the handshake that refuses a build
        // mismatch. Without one the frame is the shape every earlier build understands — which matters
        // because a shorter frame is *parseable* by an older decoder but misleading: it would read the
        // arrivals as the whole cell and dispose everything the increment did not carry.
        CoopNpcCellDelta.Base base = CoopNpcCellDelta.base("corvus", List.of(
                snapshot("alpha", "corvus", true), snapshot("beta", "corvus", true)));
        List<CoopNpcFleetSnapshot> after = List.of(
                snapshot("alpha", "corvus", true), snapshot("beta", "corvus", true),
                snapshot("gamma", "corvus", true));

        CoopNpcCellDelta.Plan unready = CoopNpcCellDelta.plan(base, after, Set.of("corvus"),
                false, 1_000L, 0L);
        CoopNpcCellDelta.Plan ready = CoopNpcCellDelta.plan(base, after, Set.of("corvus"),
                true, 1_000L, 0L);

        assertFalse(unready.delta(), "an unvalidated peer gets the whole set");
        assertEquals(CoopNpcCellDelta.REASON_PEER, unready.reason());
        assertEquals(List.of("alpha", "beta", "gamma"), unready.carried());
        assertNull(unready.frame().delta());

        assertTrue(ready.delta(), "and the very same tick is an increment once the peer is known");
        assertEquals(List.of("gamma"), ready.carried());
    }

    @Test
    void aRememberedBaseThatDoesNotVerifyFallsBackToTheWholeSet() {
        // A base whose ids do not match its own content address must never be diffed against: a diff
        // taken against a lie would silently drop whatever the lie omitted.
        CoopNpcCellDelta.Base honest = CoopNpcCellDelta.base("corvus", List.of(
                snapshot("alpha", "corvus", true), snapshot("beta", "corvus", true)));
        CoopNpcCellDelta.Base corrupted = new CoopNpcCellDelta.Base("corvus", honest.hash(),
                Map.of("alpha", "record", "beta", "record", "gamma", "record"));
        List<CoopNpcFleetSnapshot> after = List.of(
                snapshot("alpha", "corvus", true), snapshot("beta", "corvus", true));

        CoopNpcCellDelta.Plan plan = CoopNpcCellDelta.plan(corrupted, after, Set.of("corvus"),
                true, 1_000L, 0L);

        assertFalse(plan.delta());
        assertEquals(CoopNpcCellDelta.REASON_DIVERGED, plan.reason());
        assertEquals(List.of("alpha", "beta"), plan.carried());
    }

    @Test
    void aCellThatRunsOnIncrementsStillGetsAWholeSetOnTheFloor() {
        // The increment is not self-correcting on its own, so a cell may not go without a whole set:
        // a lost frame or a late joiner heals on this floor, not never.
        CoopNpcCellDelta.Base base = CoopNpcCellDelta.base("corvus", List.of(
                snapshot("alpha", "corvus", true)));
        List<CoopNpcFleetSnapshot> after = List.of(
                snapshot("alpha", "corvus", true), snapshot("beta", "corvus", true));

        CoopNpcCellDelta.Plan early = CoopNpcCellDelta.plan(base, after, Set.of("corvus"),
                true, CoopNpcCellDelta.FULL_RESYNC_INTERVAL_MILLIS - 1L, 0L);
        CoopNpcCellDelta.Plan due = CoopNpcCellDelta.plan(base, after, Set.of("corvus"),
                true, CoopNpcCellDelta.FULL_RESYNC_INTERVAL_MILLIS, 0L);

        assertTrue(early.delta());
        assertFalse(due.delta(), "the floor forces the whole set");
        assertEquals(CoopNpcCellDelta.REASON_RESYNC, due.reason());
        assertEquals(List.of("alpha", "beta"), due.carried());
    }

    // ---- the wire ---------------------------------------------------------------------------------

    @Test
    void anIncrementalFrameIsStillAReadableSetForAPreDeltaDecoder() {
        // The header keeps its two fields and both groups sit past the declared fleet count, so a
        // decoder that predates the delta group — the only kind of older peer there is — reads the
        // frame as the shorter set it literally is, without throwing on an unknown shape.
        CoopNpcFleetSnapshot carried = snapshot("gamma", "corvus", true);
        CoopNpcFleetSetSnapshot delta = new CoopNpcFleetSetSnapshot(List.of(carried), "sethash",
                Set.of("corvus"), new CoopNpcFleetSetSnapshot.Delta("basehash", List.of("beta")));
        String encoded = delta.encode();

        String[] lines = encoded.split("\n", -1);
        List<String> header = CoopFleetCodec.split(lines[0]);
        assertEquals(CoopFleetCodec.SET_HEADER_FIELD_COUNT, header.size(), "the old header shape is untouched");
        int count = Integer.parseInt(header.get(0));
        assertEquals(1, count);
        assertEquals(2, lines.length - 1 - count, "scope group, then the delta group");
        assertTrue(lines[count + 1].startsWith(CoopFleetCodec.SET_SCOPE_GROUP_TAG));
        assertTrue(lines[count + 2].startsWith(CoopFleetCodec.SET_DELTA_GROUP_TAG));

        CoopNpcFleetSetSnapshot decoded = CoopNpcFleetSetSnapshot.decode(encoded);
        assertTrue(decoded.hasDelta());
        assertEquals("basehash", decoded.delta().baseHash());
        assertEquals(List.of("beta"), decoded.delta().removed());
        assertEquals(Set.of("corvus"), decoded.scope());
        assertEquals(List.of("gamma"), ids(decoded));
    }

    @Test
    void aWholeSetFrameCarriesNoDeltaGroup() {
        String encoded = CoopNpcFleetSetSnapshot.create(
                List.of(snapshot("alpha", "corvus", true)), Set.of("corvus")).encode();

        assertFalse(encoded.contains(CoopFleetCodec.SET_DELTA_GROUP_TAG));
        assertNull(CoopNpcFleetSetSnapshot.decode(encoded).delta());
    }

    // ---- the receiver -----------------------------------------------------------------------------

    @Test
    void applyingAnIncrementLeavesUnnamedMirrorsInPlace() {
        RecordingRegistry registry = new RecordingRegistry();
        registry.registry.applySet(CoopNpcFleetSetSnapshot.create(List.of(
                snapshot("alpha", "corvus", true),
                snapshot("beta", "corvus", true)), Set.of("corvus")), 0.0);

        registry.registry.applySet(new CoopNpcFleetSetSnapshot(
                List.of(snapshot("gamma", "corvus", true)), "sethash", Set.of("corvus"),
                new CoopNpcFleetSetSnapshot.Delta("basehash", List.of("alpha"))), 1.0);

        assertEquals(List.of("beta", "gamma"), new ArrayList<>(registry.registry.fleetIds()),
                "the untouched fleet keeps its mirror; the named departure is dropped; the arrival appears");
        assertTrue(registry.mirror("alpha").disposed, "a named departure is disposed");
        assertEquals(1, registry.mirror("gamma").snapshotApplies);
        assertEquals(1, registry.mirror("beta").snapshotApplies,
                "an increment must not re-apply a fleet it did not carry");
    }

    @Test
    void applyingAnIncrementDropsOnlyTheIdsItNames() {
        RecordingRegistry registry = new RecordingRegistry();
        registry.registry.applySet(CoopNpcFleetSetSnapshot.create(List.of(
                snapshot("alpha", "corvus", true),
                snapshot("beta", "corvus", true),
                snapshot("gamma", "corvus", true)), Set.of("corvus")), 0.0);

        // A departure and nothing else: an empty fleet list under a whole-set frame would dispose the
        // other two, which is the one reading an increment must never be given.
        registry.registry.applySet(new CoopNpcFleetSetSnapshot(List.of(), "sethash", Set.of("corvus"),
                new CoopNpcFleetSetSnapshot.Delta("basehash", List.of("beta"))), 1.0);

        assertEquals(List.of("alpha", "gamma"), new ArrayList<>(registry.registry.fleetIds()));
        assertFalse(registry.mirror("alpha").disposed);
        assertFalse(registry.mirror("gamma").disposed);
    }

    // ---- the engine stub --------------------------------------------------------------------------

    private CoopNpcFleetReplicator replicator(RecordingNetService service, CoopSessionState session) {
        return new CoopNpcFleetReplicator(service, session, () -> 0L, new CoopStreamClock(), sent::add);
    }

    private static CoopNpcFleetSetSnapshot decodeSet(CoopMessages.Message message) {
        return CoopNpcFleetSetSnapshot.decode(CoopMessages.requiredPayloadString(message, "set"));
    }

    private static List<String> ids(CoopNpcFleetSetSnapshot set) {
        List<String> ids = new ArrayList<>();
        for (CoopNpcFleetSnapshot fleet : set.fleets()) {
            ids.add(fleet.coopFleetId());
        }
        return ids;
    }

    private static CoopNpcFleetSnapshot snapshot(String id, String locationId, boolean transponderOn) {
        return CoopNpcFleetSnapshot.create(id, "hegemony", "Name " + id, locationId, 1f, 2f, 0f, 0f,
                transponderOn, new CoopSensorSync.Profile(150f, 0f, 0f, 1f, 90f), "",
                List.of(new CoopFleetSnapshot.Member("m-" + id, "lasher", "lasher_Standard",
                        "Ship", "Cpt", 0.8f, 1.0f)));
    }

    /** One NPC fleet whose engine answers are all fields, so a test can move any of them. */
    private static final class Mob {
        private final String id;
        private String location;
        private String name = "Patrol";
        private boolean transponder = true;
        private float cr = 0.9f;
        private float hull = 1f;
        private String action = "";

        private Mob(String id, String location) {
            this.id = id;
            this.location = location;
        }
    }

    /** Two systems, a player fleet that can jump, and the fleets a test puts in them. */
    private final class World {
        private final Map<String, Mob> mobs = new LinkedHashMap<>();
        private String playerLocation = "corvus";
        private final LocationAPI corvus;
        private final LocationAPI magec;
        private final SectorAPI sector;

        private World() {
            CampaignFleetAPI player = (CampaignFleetAPI) stub(CampaignFleetAPI.class, (name, args) -> switch (name) {
                case "getId" -> "player-fleet";
                case "getContainingLocation" -> location(playerLocation);
                case "getLocation" -> new Vector2f(0f, 0f);
                default -> null;
            });
            corvus = (LocationAPI) stub(LocationAPI.class, (name, args) -> switch (name) {
                case "getId" -> "corvus";
                case "getFleets" -> fleetsIn("corvus", player);
                default -> null;
            });
            magec = (LocationAPI) stub(LocationAPI.class, (name, args) -> switch (name) {
                case "getId" -> "magec";
                case "getFleets" -> fleetsIn("magec", player);
                default -> null;
            });
            sector = (SectorAPI) stub(SectorAPI.class, (name, args) -> switch (name) {
                case "getPlayerFleet" -> player;
                case "getCurrentLocation" -> location(playerLocation);
                case "getAllLocations" -> new ArrayList<>(List.of(corvus, magec));
                default -> null;
            });
        }

        private Mob add(String id) {
            Mob mob = new Mob(id, "corvus");
            mobs.put(id, mob);
            return mob;
        }

        private Mob mob(String id) {
            return mobs.get(id);
        }

        private void despawn(String id) {
            Mob mob = mobs.get(id);
            if (mob != null) {
                mob.location = null;
            }
        }

        private LocationAPI location(String id) {
            if ("corvus".equals(id)) {
                return corvus;
            }
            return "magec".equals(id) ? magec : null;
        }

        private List<CampaignFleetAPI> fleetsIn(String locationId, CampaignFleetAPI player) {
            List<CampaignFleetAPI> here = new ArrayList<>();
            if (locationId.equals(playerLocation)) {
                here.add(player);
            }
            for (Mob mob : mobs.values()) {
                if (locationId.equals(mob.location)) {
                    here.add(fleetOf(mob));
                }
            }
            return here;
        }

        private CampaignFleetAPI fleetOf(Mob mob) {
            return (CampaignFleetAPI) stub(CampaignFleetAPI.class, (name, args) -> switch (name) {
                case "getId" -> mob.id;
                case "getName" -> mob.name;
                case "getContainingLocation" -> location(mob.location);
                case "getLocation" -> new Vector2f(100f, 200f);
                case "getVelocity" -> new Vector2f(0f, 0f);
                case "getFleetData" -> fleetData(mob);
                case "isTransponderOn" -> mob.transponder;
                case "getNullAIActionText" -> mob.action;
                default -> null;
            });
        }

        private Object fleetData(Mob mob) {
            Object repairTracker = stub(RepairTrackerAPI.class, (name, args) ->
                    "getCR".equals(name) ? mob.cr : null);
            Object status = stub(FleetMemberStatusAPI.class, (name, args) ->
                    "getHullFraction".equals(name) ? mob.hull : null);
            FleetMemberAPI member = (FleetMemberAPI) stub(FleetMemberAPI.class, (name, args) -> switch (name) {
                case "getId" -> "member-" + mob.id;
                case "getShipName" -> "ISS " + mob.name;
                case "isFighterWing" -> false;
                case "getRepairTracker" -> repairTracker;
                case "getStatus" -> status;
                default -> null;
            });
            return stub(FleetDataAPI.class, (name, args) ->
                    "getMembersListCopy".equals(name) ? new ArrayList<>(List.of(member)) : null);
        }
    }

    /** A registry whose mirrors are the recording fake, keyed by the id the registry creates them for. */
    private static final class RecordingRegistry {
        private final Map<String, RecordingMirror> created = new LinkedHashMap<>();
        private final CoopFleetMirrorRegistry registry =
                new CoopFleetMirrorRegistry(() -> new RecordingMirror(created));

        private RecordingMirror mirror(String id) {
            RecordingMirror mirror = created.get(id);
            assertTrue(mirror != null, "no mirror was created for " + id);
            return mirror;
        }
    }

    /**
     * One fake mirror per registry entry. The factory receives no id, so each fake registers itself
     * under the id of the first snapshot it is handed; {@link #id} is the registry key it was made for.
     */
    private static final class RecordingMirror implements CoopNpcMirror {
        private final Map<String, RecordingMirror> created;
        private String id;
        private int snapshotApplies;
        private boolean disposed;

        private RecordingMirror(Map<String, RecordingMirror> created) {
            this.created = created;
        }

        @Override
        public void applySnapshot(CoopNpcFleetSnapshot snapshot, double sampleTimeSeconds) {
            snapshotApplies++;
            if (id == null) {
                id = snapshot.coopFleetId();
                created.put(id, this);
            }
        }

        @Override
        public void applyMotion(CoopNpcFleetMotion motion, double sampleTimeSeconds) {
        }

        @Override
        public void dispose() {
            disposed = true;
        }
    }

    private static Object stub(Class<?> type, java.util.function.BiFunction<String, Object[], Object> answers) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> {
                    Object answer = answers.apply(method.getName(), args);
                    return answer == null ? ProxyDefaults.defaultValue(method.getReturnType()) : answer;
                });
    }
}
