package coop.combat.live;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.FluxTrackerAPI;
import com.fs.starfarer.api.combat.ShieldAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import coop.combat.live.CoopCombatNetCodec.CombatInit;
import coop.combat.live.CoopCombatNetCodec.PilotInput;
import coop.combat.live.CoopCombatNetCodec.ShipSpawn;
import coop.combat.live.CoopCombatNetCodec.ShipStateBatch;
import coop.combat.live.CoopCombatNetCodec.ShipStateSample;
import coop.combat.live.CoopCombatNetCodec.SlotWeapon;
import coop.net.CoopMessages;
import coop.net.CoopNetService;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.vector.Vector2f;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Headless end-to-end test of the live co-op battle wire path
 * {@code authority -> CoopCombatNetCodec -> CoopLiveCombatSession -> CoopLiveCombatClient}.
 *
 * <p>The real {@code CoopLiveCombatAuthority.onFrame} and {@code CoopLiveCombatClient.onFrame}
 * cannot run outside the game: they hard-depend on {@code CombatEngineAPI.getFleetManager()} and on
 * {@code Global.getSettings()} for variant/hull lookup. What this test does instead is drive the
 * exact pieces of that path that carry the data:
 *
 * <ol>
 *   <li>The authority's wire output — {@link CoopCombatNetCodec#encodeSpawn} for each new ship and
 *       {@link CoopCombatNetCodec#encodeShipStateChunks} for the throttled state stream, captured by
 *       a {@link CoopLiveCombatAuthority.Transport} fake (the two calls the authority makes at
 *       {@code CoopLiveCombatAuthority} lines 160 and 661-665).</li>
 *   <li>{@code CoopNetPump}'s inbound routing — decode, then {@code session.enqueueSpawn} /
 *       {@code session.enqueueState} (mirrors {@code CoopNetPump} lines 12201 and 12229).</li>
 *   <li>The client's consumption of those queues, and the two state-application steps that are
 *       engine-free: {@code applyShipStates} (kinematics, hull, CR, flux, shield, turret) and
 *       {@code advanceInterpolation} (smooth motion between two ticks). Both are private, so they
 *       are invoked reflectively against a {@link ShipAPI} dynamic proxy — no Mockito, no engine.</li>
 * </ol>
 *
 * <p>Frames are encoded once and then decoded, never passed as objects, so a field the codec drops
 * or a chunk the codec truncates fails the test instead of being papered over.
 */
class CoopLiveCombatRoundTripTest {

    private static final String BATTLE = "battle-live-1";

    // ---- wire helpers ---------------------------------------------------------------------------

    private record WireFrame(CoopMessages.Type type, String body, boolean udp) {
    }

    /** Stand-in for the pump's socket pair: records exactly what the authority hands to the wire. */
    private static final class RecordingTransport implements CoopLiveCombatAuthority.Transport {
        final List<WireFrame> frames = new ArrayList<>();

        @Override
        public void sendTcp(CoopMessages.Type type, String body) {
            frames.add(new WireFrame(type, body, false));
        }

        @Override
        public void sendUdp(CoopMessages.Type type, String body, long nowMillis) {
            frames.add(new WireFrame(type, body, true));
        }

        List<WireFrame> of(CoopMessages.Type type) {
            List<WireFrame> out = new ArrayList<>();
            for (WireFrame f : frames) {
                if (f.type() == type) {
                    out.add(f);
                }
            }
            return out;
        }
    }

    /** The pump's inbound half: decode the body, hand the record to the session queue. */
    private static void routeThroughPump(CoopLiveCombatSession session, WireFrame frame) {
        switch (frame.type()) {
            case COMBAT_SPAWN -> session.enqueueSpawn(CoopCombatNetCodec.decodeSpawn(frame.body()));
            case COMBAT_STATE -> session.enqueueState(CoopCombatNetCodec.decodeShipState(frame.body()));
            default -> fail("unexpected live-combat frame on the wire: " + frame.type());
        }
    }

    // ---- 1. authority -> codec -> session queue -> client poll ----------------------------------

    @Test
    void authoritySpawnFramesSurviveTheCodecAndLandInTheClientQueue() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);
        assertEquals(CoopLiveCombatSession.Role.AUTHORITY, session.role());

        RecordingTransport wire = new RecordingTransport();
        // Constructing the authority headlessly is legal; only its onFrame needs the engine. It is
        // held so the transport fake is exercised through the same interface the authority uses.
        CoopLiveCombatAuthority authority =
                new CoopLiveCombatAuthority(session, wire, () -> 1_000L, "Host");
        assertNotNull(authority);

        // Data as the authority builds it for a player capital and for its fighter wing (discovery
        // itself needs CombatEngineAPI/ShipAPI, so the records are constructed here).
        ShipSpawn capital = new ShipSpawn(BATTLE, 7, 0, "guest-1", "mem-77",
                "onslaught", "onslaught_Standard", "ISS Bulwark",
                35, 20,
                List.of(new SlotWeapon("WS 001", "hephag"), new SlotWeapon("WS 002", "flak")),
                List.of("heavyarmor", "targetingunit"),
                List.of("fluxdistributor"),
                List.of(),
                -450.5f, -3200f, 90f, 12.5f, -3.5f, 18500f, 20000f, 0.7f,
                false, false, 0);
        ShipSpawn fighter = new ShipSpawn(BATTLE, 8, 0, "guest-1", "mem-77",
                "talon", "talon_wing", "Talon",
                0, 0, List.of(), List.of(),
                List.of(),
                List.of("talon_wing"),
                1200.5f, -2900f, 12f, 250.5f, 0f, 400f, 400f, 0.5f,
                true, false, 7);

        // Authority step 3 (line 160): every new ship goes out reliably over TCP, encoded.
        wire.sendTcp(CoopMessages.Type.COMBAT_SPAWN, CoopCombatNetCodec.encodeSpawn(capital));
        wire.sendTcp(CoopMessages.Type.COMBAT_SPAWN, CoopCombatNetCodec.encodeSpawn(fighter));
        assertEquals(2, wire.of(CoopMessages.Type.COMBAT_SPAWN).size());
        assertTrue(wire.of(CoopMessages.Type.COMBAT_SPAWN).get(0).body().startsWith("CS|"),
                "spawn frames must be CS|-tagged bodies");

        // Client side sees COMBAT_INIT first (it clears the buffers), then the buffered spawns; the
        // init travels the same wire, so encode/decode it instead of handing the record over.
        CombatInit init = new CombatInit(BATTLE, 18000f, 16000f, "Host", "guest-1", 7, List.of());
        CombatInit decodedInit = CoopCombatNetCodec.decodeInit(CoopCombatNetCodec.encodeInit(init));
        assertNotNull(decodedInit);
        session.acceptClientInit(decodedInit, "host");
        assertEquals(CoopLiveCombatSession.Role.CLIENT, session.role());
        for (WireFrame frame : wire.frames) {
            routeThroughPump(session, frame);
        }

        // Client step 1 of onFrame: drain in arrival order.
        ShipSpawn gotCapital = session.pollSpawn();
        ShipSpawn gotFighter = session.pollSpawn();
        assertNull(session.pollSpawn(), "exactly two spawn frames were sent, none may be invented");

        assertNotNull(gotCapital);
        assertNotNull(gotFighter);
        // Whole-record equality: netId, owner, hull/variant/name, vents/caps, weapons, mods, wings,
        // position, facing, velocity, hull, CR, fighter/module flags and parentNetId.
        assertEquals(capital, gotCapital, "capital spawn lost data on the wire");
        assertEquals(fighter, gotFighter, "fighter spawn lost data on the wire");
        assertEquals(7, gotCapital.netId());
        assertEquals(7, gotFighter.parentNetId());
        assertTrue(gotFighter.fighter());
        assertEquals(18000f, session.activeClientInit().mapWidth(), 0.01f);
        assertEquals(7, session.pilotedShipNetId());
    }

    // ---- 2. authority state stream -> chunked codec -> session queue ---------------------------

    @Test
    void shipStateChunksArriveCompleteAndInOrderWithKinematicsIntact() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18000f, 16000f, "Host", "guest-1", 1, List.of()), "host");

        // Twelve ships with turrets is more than one 860-char UDP body: the codec must split the
        // tick into several chunks that all carry the same tickSeq.
        List<ShipStateSample> samples = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            samples.add(new ShipStateSample(i,
                    i * 120.5f, -i * 78.25f, i * 3.25f, -i * 1.5f,
                    (i * 30f) % 360f, i * 0.5f,
                    4200f - i * 7.5f, 5000f, 0.8f,
                    1200.5f, 450.5f, 0f,
                    CoopCombatNetCodec.FLAG_SHIELD_ON, 12f, 90f,
                    0, 0f, 0, 0f,
                    new int[]{45, 90, 181, 270},
                    new int[]{12, -1, 4, 8},
                    0b0001, 0b0010));
        }

        RecordingTransport wire = new RecordingTransport();
        for (String chunk : CoopCombatNetCodec.encodeShipStateChunks(
                BATTLE, 4242, samples, CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT)) {
            wire.sendUdp(CoopMessages.Type.COMBAT_STATE, chunk, 5_000L);
        }
        List<WireFrame> chunks = wire.of(CoopMessages.Type.COMBAT_STATE);
        assertTrue(chunks.size() >= 2, "12 turreted ships must not fit one UDP body");

        for (WireFrame chunk : chunks) {
            assertTrue(chunk.body().length() <= CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT,
                    "chunk exceeded the UDP body budget: " + chunk.body().length());
            String datagram = CoopMessages.datagram("sess1234", "host",
                    CoopMessages.Type.COMBAT_STATE,
                    List.of(new CoopMessages.DatagramSection(100L, 123456L, 0, chunk.body())));
            assertTrue(CoopMessages.utf8Length(datagram) <= CoopNetService.MAX_DATAGRAM_BYTES,
                    "wrapped datagram exceeded " + CoopNetService.MAX_DATAGRAM_BYTES + " B: "
                            + CoopMessages.utf8Length(datagram));
            routeThroughPump(session, chunk);
        }

        List<ShipStateSample> received = new ArrayList<>();
        ShipStateBatch batch;
        while ((batch = session.pollState()) != null) {
            assertEquals(BATTLE, batch.battleId());
            // Every chunk of one tick repeats the tick: that is what lets the client's
            // `tickSeq >= lastStateTickSeq` acceptance apply all chunks of a tick and drop only
            // strictly older ones.
            assertEquals(4242, batch.tickSeq(), "all chunks of a tick must share its tickSeq");
            received.addAll(batch.ships());
        }
        assertEquals(12, received.size(), "the split must not lose or duplicate a ship");

        for (int i = 0; i < received.size(); i++) {
            ShipStateSample got = received.get(i);
            ShipStateSample want = samples.get(i);
            assertEquals(want.netId(), got.netId(), "ship order inside the tick must be preserved");
            // Position is raw IEEE-754 on the wire: exact.
            assertEquals(want.x(), got.x(), 0.001f);
            assertEquals(want.y(), got.y(), 0.001f);
            // Velocity is quantized to 1/4 unit/s.
            assertEquals(want.vx(), got.vx(), 0.13f);
            assertEquals(want.vy(), got.vy(), 0.13f);
            // Facing/angVel: 16-bit angle, 1/16 rad/s.
            assertEquals(want.facing(), got.facing(), 0.01f);
            assertEquals(want.angVel(), got.angVel(), 0.04f);
            assertEquals(want.hp(), got.hp(), 0.001f);
            assertEquals(want.maxHp(), got.maxHp(), 0.001f);
            assertEquals(want.cr(), got.cr(), 0.01f);
            assertEquals(want.currFlux(), got.currFlux(), 0.001f);
            assertEquals(want.hardFlux(), got.hardFlux(), 0.001f);
            assertEquals(want.flags(), got.flags());
            assertEquals(want.shieldFacing(), got.shieldFacing(), 0.01f);
            assertEquals(want.shieldArc(), got.shieldArc(), 0.01f);
            assertEquals(want.turretAnglesDeg().length, got.turretAnglesDeg().length);
            for (int t = 0; t < want.turretAnglesDeg().length; t++) {
                assertEquals(want.turretAnglesDeg()[t], got.turretAnglesDeg()[t], 2,
                        "8-bit turret angle may round by at most one step");
                assertEquals(want.weaponAmmo()[t], got.weaponAmmo()[t]);
            }
            assertEquals(want.disabledWeaponMask(), got.disabledWeaponMask());
            assertEquals(want.autofireMask(), got.autofireMask());
        }
    }

    // ---- 3. re-delivery and stale ticks do not corrupt the queue --------------------------------

    @Test
    void redeliveredSpawnAndStaleTickLeaveQueueOrderUntouched() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18000f, 16000f, "Host", "guest-1", 1, List.of()), "host");

        String spawnBody = CoopCombatNetCodec.encodeSpawn(new ShipSpawn(BATTLE, 9, 1, "host", "mem-9",
                "hammerhead", "hammerhead_Elite", "ISS Hammer", 10, 10,
                List.of(new SlotWeapon("WS 000", "chaingun")), List.of(), List.of(), List.of(),
                0f, 0f, 0f, 0f, 0f, 5000f, 6000f, 0.7f, false, false, 0));

        // A reliable channel may deliver the same spawn twice; the queue keeps both frames in
        // arrival order and the client's containsKey guard (tested below) is what stops the double
        // spawn. Nothing is silently swallowed here.
        routeThroughPump(session, new WireFrame(CoopMessages.Type.COMBAT_SPAWN, spawnBody, false));
        routeThroughPump(session, new WireFrame(CoopMessages.Type.COMBAT_SPAWN, spawnBody, false));
        assertEquals(9, session.pollSpawn().netId());
        assertEquals(9, session.pollSpawn().netId());
        assertNull(session.pollSpawn());

        // UDP redundancy can replay a whole tick; a late tick must not jump the queue.
        List<ShipStateSample> a = List.of(sample(9, 100f, 100f, 200f, 0f, 0f));
        List<ShipStateSample> b = List.of(sample(9, 140f, 100f, 200f, 0f, 0f));
        String newer = CoopCombatNetCodec.encodeShipStateChunks(
                BATTLE, 20, a, CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT).get(0);
        String older = CoopCombatNetCodec.encodeShipStateChunks(
                BATTLE, 19, b, CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT).get(0);
        routeThroughPump(session, new WireFrame(CoopMessages.Type.COMBAT_STATE, newer, true));
        routeThroughPump(session, new WireFrame(CoopMessages.Type.COMBAT_STATE, newer, true));
        routeThroughPump(session, new WireFrame(CoopMessages.Type.COMBAT_STATE, older, true));

        assertEquals(20, session.pollState().tickSeq());
        assertEquals(20, session.pollState().tickSeq(), "a replayed tick must stay a separate frame");
        assertEquals(19, session.pollState().tickSeq(),
                "a stale tick must stay behind the newer ones, not be reordered or merged");
        assertNull(session.pollState());
    }

    // ---- 4. client applies a decoded state and interpolates towards the next one ----------------

    @Test
    void clientAppliesDecodedStateAndInterpolatesTowardsTheNextTick() throws Exception {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18000f, 16000f, "Host", "guest-1", 7, List.of()), "host");

        CoopLiveCombatClient client = new CoopLiveCombatClient(session, new RecordingTransport(), "Alex");
        FakeShip fake = new FakeShip();
        // The puppet ship arrives already facing where the spawn said (spawnShipFromNet sets it via
        // the engine); only facing lerping below depends on this value.
        fake.facing = 350f;
        shipsByNetId(client).put(7, fake.proxy);
        assertSame(fake.proxy, shipsByNetId(client).get(7));

        // Tick 100: the ship sits at the origin, throttle up, shield up, turret trained.
        applyState(client, batch(100, sample(7, 0f, 0f, 200f, 0f, 350f,
                4200f, 5000f, 0.8f, 1200f, 450f,
                CoopCombatNetCodec.FLAG_SHIELD_ON, 12f, 90f, 45, 12)), 1_000L);

        assertEquals(4200f, fake.hitpoints, 0.5f, "streamed hull must reach the puppet ship");
        assertEquals(0.8f, fake.cr, 0.01f, "streamed CR must reach the puppet ship");
        assertEquals(1200f, fake.flux.currFlux, 0.5f, "streamed flux must reach the puppet ship");
        assertEquals(450f, fake.flux.hardFlux, 0.5f);
        assertTrue(fake.shield.on, "FLAG_SHIELD_ON must raise the puppet shield");
        assertEquals(12f, fake.shield.facing, 0.02f);
        assertEquals(90f, fake.shield.activeArc, 0.02f);
        assertEquals(1, fake.weapons.size());
        assertEquals(45f, fake.weapons.get(0).currAngle, 2f, "turret must follow the host");
        assertEquals(12, fake.weapons.get(0).ammo);
        assertTrue(fake.calls.contains("setPhased"), "phase state is applied every batch");

        // Nothing to move towards yet: the target is the ship's own position.
        interpolate(client, 1f / 60f, 1_000L);
        assertEquals(0f, fake.loc.x, 0.001f);
        assertEquals(0f, fake.loc.y, 0.001f);

        // Tick 101 (16 ms later): 40 units forward, 15 to the side, still 200 u/s forward.
        applyState(client, batch(101, sample(7, 40f, 15f, 200f, 30f, 20f,
                4100f, 5000f, 0.8f, 1300f, 500f,
                0, 0f, 0f, 45, 12)), 1_016L);
        assertFalse(fake.shield.on, "clearing FLAG_SHIELD_ON must drop the puppet shield");
        assertEquals(4100f, fake.hitpoints, 0.5f);

        interpolate(client, 1f / 60f, 1_016L);
        float afterFirstStep = fake.loc.x;
        assertTrue(afterFirstStep > 1f && afterFirstStep < 39f,
                "one 16 ms step must move the ship towards the new position, not snap to it; got "
                        + afterFirstStep);
        assertTrue(fake.loc.y > 0f && fake.loc.y < 15f);
        assertEquals(200f, fake.vel.x, 0.01f, "authoritative velocity must be copied onto the ship");
        assertEquals(30f, fake.vel.y, 0.01f);
        // 350 deg -> 20 deg is a +30 deg turn across the wrap point, 30 % of the way.
        assertEquals(359f, fake.facing, 0.5f, "facing must lerp the short way around 360");

        // Same tick, one frame later: dead reckoning carries the target forward, so the ship keeps
        // moving instead of freezing between ticks.
        interpolate(client, 1f / 60f, 1_032L);
        assertTrue(fake.loc.x > afterFirstStep + 1f,
                "between ticks the ship must keep moving (dead reckoning), got " + fake.loc.x
                        + " after " + afterFirstStep);
        assertTrue(fake.loc.x < 45f, "dead reckoning must not overshoot the next tick's position");

        // A jump far past the 400-unit snap radius (phase skim / teleport) must land exactly.
        applyState(client, batch(102, sample(7, 2_400f, -800f, 0f, 0f, 0f,
                4000f, 5000f, 0.8f, 0f, 0f, 0, 0f, 0f, 0, -1)), 1_048L);
        interpolate(client, 1f / 60f, 1_048L);
        assertEquals(2_400f, fake.loc.x, 0.001f, "teleports past the snap radius must not glide");
        assertEquals(-800f, fake.loc.y, 0.001f);
        assertEquals(0f, fake.vel.x, 0.001f);

        // A sample for a ship the client never spawned is ignored, not a crash.
        applyState(client, batch(103, sample(999, 1f, 1f, 0f, 0f, 0f,
                1f, 1f, 0f, 0f, 0f, 0, 0f, 0f, 0, -1)), 1_050L);
        assertEquals(1, shipsByNetId(client).size());
    }

    // ---- 5. a re-delivered spawn is dropped before it can double-spawn ---------------------------

    @Test
    void reDeliveredSpawnIsDroppedByTheClientWithoutTouchingTheEngine() throws Exception {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(
                new CombatInit(BATTLE, 18000f, 16000f, "Host", "guest-1", 7, List.of()), "host");

        CoopLiveCombatClient client = new CoopLiveCombatClient(session, new RecordingTransport(), "Alex");
        FakeShip alreadySpawned = new FakeShip();
        shipsByNetId(client).put(7, alreadySpawned.proxy);

        // Any call into the fleet manager would mean the guard failed; this proxy records them.
        List<String> engineCalls = new ArrayList<>();
        CombatEngineAPI engine = engineProxy(engineCalls);

        ShipSpawn duplicate = new ShipSpawn(BATTLE, 7, 0, "guest-1", "mem-77",
                "onslaught", "onslaught_Standard", "ISS Bulwark", 35, 20,
                List.of(), List.of(), List.of(), List.of(),
                -450.5f, -3200f, 90f, 12.5f, -3.5f, 18500f, 20000f, 0.7f, false, false, 0);
        spawnShipFromNet(client, engine, duplicate);

        assertTrue(engineCalls.isEmpty(),
                "a spawn for an already-known netId must return before the engine is touched: "
                        + engineCalls);
        assertSame(alreadySpawned.proxy, shipsByNetId(client).get(7));
        assertEquals(1, shipsByNetId(client).size());
    }

    // ---- 6. authority side of the same wire: pilot input ordering -------------------------------

    @Test
    void decodedPilotInputFromThePartnerReachesTheAuthorityInOrder() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner("guest-1", "Alice");
        session.beginAuthorityBattle(BATTLE);

        String older = CoopCombatNetCodec.encodeInput(
                new PilotInput(BATTLE, 41, 7, CoopCombatNetCodec.CMD_TURN_LEFT, 250f, -90f, 0, 0b01));
        String newer = CoopCombatNetCodec.encodeInput(
                new PilotInput(BATTLE, 42, 7, CoopCombatNetCodec.CMD_ACCEL, 600f, 120f, 2, 0b11));
        String otherBattle = CoopCombatNetCodec.encodeInput(
                new PilotInput("battle-other", 99, 7, 0, 0f, 0f, 0, 0));

        // Pump routing for COMBAT_INPUT (CoopNetPump line 12227): decode then accept.
        PilotInput decodedNewer = CoopCombatNetCodec.decodeInput(newer);
        assertNotNull(decodedNewer);
        session.acceptPilotInput(decodedNewer, 2_000L);
        session.acceptPilotInput(CoopCombatNetCodec.decodeInput(older), 2_010L);
        session.acceptPilotInput(CoopCombatNetCodec.decodeInput(otherBattle), 2_020L);

        PilotInput latest = session.latestPilotInput();
        assertNotNull(latest);
        assertEquals(42, latest.seq(), "an out-of-order input must not overwrite a newer one");
        assertEquals(600f, latest.mouseX(), 0.01f);
        assertEquals(2, latest.selectedGroup());
        assertEquals(0b11, latest.autofireMask());
        assertEquals(2_000L, session.latestPilotInputAtMillis(),
                "only an accepted input refreshes the liveness stamp");
    }

    // ---- fake ship (dynamic proxy: no Mockito, no engine) ---------------------------------------

    private static final class FakeShip implements InvocationHandler {
        final Vector2f loc = new Vector2f(0f, 0f);
        final Vector2f vel = new Vector2f(0f, 0f);
        final FakeFlux flux = new FakeFlux();
        final FakeShield shield = new FakeShield();
        final List<FakeWeapon> weapons = new ArrayList<>();
        final List<String> calls = new ArrayList<>();
        final ShipAPI proxy;

        float facing;
        float angVel;
        float hitpoints;
        float maxHitpoints = 5000f;
        float cr;
        boolean phased;
        boolean alive = true;
        boolean fighter;

        FakeShip() {
            weapons.add(new FakeWeapon());
            proxy = (ShipAPI) Proxy.newProxyInstance(
                    CoopLiveCombatClient.class.getClassLoader(),
                    new Class<?>[]{ShipAPI.class}, this);
        }

        @Override
        public Object invoke(Object self, Method method, Object[] args) {
            String name = method.getName();
            switch (name) {
                case "getLocation": return loc;
                case "getVelocity": return vel;
                case "getFacing": return facing;
                case "setFacing": {
                    calls.add(name);
                    facing = (Float) args[0];
                    return null;
                }
                case "getAngularVelocity": return angVel;
                case "setAngularVelocity": {
                    calls.add(name);
                    angVel = (Float) args[0];
                    return null;
                }
                case "isAlive": return alive;
                case "isFighter": return fighter;
                case "getHitpoints": return hitpoints;
                case "getMaxHitpoints": return maxHitpoints;
                case "setHitpoints": {
                    calls.add(name);
                    hitpoints = (Float) args[0];
                    return null;
                }
                case "setCurrentCR": {
                    calls.add(name);
                    cr = (Float) args[0];
                    return null;
                }
                case "setPhased": {
                    calls.add(name);
                    phased = (Boolean) args[0];
                    return null;
                }
                case "getShield": return shield.proxy;
                case "getFluxTracker": return flux.proxy;
                case "getSystem":
                case "getPhaseCloak": return null;
                case "getAllWeapons": return weaponProxies();
                case "getWeaponGroupsCopy": return null;
                case "toString": return "FakeShip";
                case "hashCode": return System.identityHashCode(self);
                case "equals": return self == args[0];
                default: {
                    calls.add(name);
                    return defaultReturn(method.getReturnType());
                }
            }
        }

        private List<WeaponAPI> weaponProxies() {
            List<WeaponAPI> list = new ArrayList<>();
            for (FakeWeapon w : weapons) {
                list.add(w.proxy);
            }
            return list;
        }
    }

    private static final class FakeFlux implements InvocationHandler {
        final FluxTrackerAPI proxy;
        float currFlux;
        float hardFlux;

        FakeFlux() {
            proxy = (FluxTrackerAPI) Proxy.newProxyInstance(
                    CoopLiveCombatClient.class.getClassLoader(),
                    new Class<?>[]{FluxTrackerAPI.class}, this);
        }

        @Override
        public Object invoke(Object self, Method method, Object[] args) {
            switch (method.getName()) {
                case "setCurrFlux": {
                    currFlux = (Float) args[0];
                    return null;
                }
                case "setHardFlux": {
                    hardFlux = (Float) args[0];
                    return null;
                }
                case "getCurrFlux": return currFlux;
                case "getHardFlux": return hardFlux;
                case "hashCode": return System.identityHashCode(self);
                case "equals": return self == args[0];
                default: return defaultReturn(method.getReturnType());
            }
        }
    }

    private static final class FakeShield implements InvocationHandler {
        final ShieldAPI proxy;
        boolean on;
        float facing;
        float activeArc;

        FakeShield() {
            proxy = (ShieldAPI) Proxy.newProxyInstance(
                    CoopLiveCombatClient.class.getClassLoader(),
                    new Class<?>[]{ShieldAPI.class}, this);
        }

        @Override
        public Object invoke(Object self, Method method, Object[] args) {
            switch (method.getName()) {
                case "getType": return ShieldAPI.ShieldType.FRONT;
                case "isOn": return on;
                case "isOff": return !on;
                case "toggleOn": {
                    on = true;
                    return null;
                }
                case "toggleOff": {
                    on = false;
                    return null;
                }
                case "forceFacing": {
                    facing = (Float) args[0];
                    return null;
                }
                case "setActiveArc": {
                    activeArc = (Float) args[0];
                    return null;
                }
                case "getFacing": return facing;
                case "getActiveArc": return activeArc;
                case "hashCode": return System.identityHashCode(self);
                case "equals": return self == args[0];
                default: return defaultReturn(method.getReturnType());
            }
        }
    }

    private static final class FakeWeapon implements InvocationHandler {
        final WeaponAPI proxy;
        float currAngle;
        int ammo;
        boolean disabled;

        FakeWeapon() {
            proxy = (WeaponAPI) Proxy.newProxyInstance(
                    CoopLiveCombatClient.class.getClassLoader(),
                    new Class<?>[]{WeaponAPI.class}, this);
        }

        @Override
        public Object invoke(Object self, Method method, Object[] args) {
            switch (method.getName()) {
                case "setCurrAngle": {
                    currAngle = (Float) args[0];
                    return null;
                }
                case "getCurrAngle": return currAngle;
                case "usesAmmo": return true;
                case "getAmmo": return ammo;
                case "setAmmo": {
                    ammo = (Integer) args[0];
                    return null;
                }
                case "isDisabled": return disabled;
                case "disable": {
                    disabled = true;
                    return null;
                }
                case "repair": {
                    disabled = false;
                    return null;
                }
                case "hashCode": return System.identityHashCode(self);
                case "equals": return self == args[0];
                default: return defaultReturn(method.getReturnType());
            }
        }
    }

    private static Object defaultReturn(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == char.class) {
            return (char) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        return 0;
    }

    private static CombatEngineAPI engineProxy(List<String> calls) {
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CoopLiveCombatClient.class.getClassLoader(),
                new Class<?>[]{CombatEngineAPI.class},
                (self, method, args) -> {
                    calls.add(method.getName());
                    return defaultReturn(method.getReturnType());
                });
    }

    // ---- sample / reflection plumbing ------------------------------------------------------------

    private static ShipStateSample sample(int netId, float x, float y, float vx, float vy, float facing) {
        return new ShipStateSample(netId, x, y, vx, vy, facing, 0f,
                5000f, 5000f, 0.7f, 0f, 0f, 0f, 0, facing, 0f,
                0, 0f, 0, 0f, new int[0], new int[0], 0, 0);
    }

    private static ShipStateSample sample(int netId, float x, float y, float vx, float vy, float facing,
                                          float hp, float maxHp, float cr,
                                          float currFlux, float hardFlux,
                                          int flags, float shieldFacing, float shieldArc,
                                          int turretAngle, int ammo) {
        return new ShipStateSample(netId, x, y, vx, vy, facing, 0f,
                hp, maxHp, cr, currFlux, hardFlux, 0f, flags, shieldFacing, shieldArc,
                0, 0f, 0, 0f,
                new int[]{turretAngle}, new int[]{ammo}, 0, 0);
    }

    private static ShipStateBatch batch(int tickSeq, ShipStateSample... ships) {
        return new ShipStateBatch(BATTLE, tickSeq, List.of(ships));
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, ShipAPI> shipsByNetId(CoopLiveCombatClient client) throws Exception {
        return (Map<Integer, ShipAPI>) field(client, "shipsByNetId");
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = CoopLiveCombatClient.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void applyState(CoopLiveCombatClient client, ShipStateBatch batch, long nowMillis)
            throws Exception {
        invoke(client, "applyShipStates", new Class<?>[]{ShipStateBatch.class, long.class},
                batch, nowMillis);
    }

    private static void interpolate(CoopLiveCombatClient client, float dt, long nowMillis)
            throws Exception {
        invoke(client, "advanceInterpolation", new Class<?>[]{float.class, long.class}, dt, nowMillis);
    }

    private static void spawnShipFromNet(CoopLiveCombatClient client, CombatEngineAPI engine,
                                         ShipSpawn spawn) throws Exception {
        invoke(client, "spawnShipFromNet",
                new Class<?>[]{CombatEngineAPI.class, ShipSpawn.class, long.class},
                engine, spawn, System.currentTimeMillis());
    }

    private static void invoke(Object target, String name, Class<?>[] types, Object... args)
            throws Exception {
        Method m = CoopLiveCombatClient.class.getDeclaredMethod(name, types);
        m.setAccessible(true);
        try {
            m.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof Exception e) {
                throw e;
            }
            if (cause instanceof Error e) {
                throw e;
            }
            throw ex;
        }
    }

}
