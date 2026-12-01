package coop.combat.live;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import coop.combat.live.CoopCombatNetCodec.CombatEvent;
import coop.combat.live.CoopCombatNetCodec.CombatInit;
import coop.net.CoopMessages;
import org.junit.jupiter.api.Test;
import org.lwjgl.input.Keyboard;
import org.lwjgl.util.vector.Vector2f;

import java.lang.reflect.Field;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ship switching and the observer camera, from the key to the seat.
 *
 * <p>Two live reports drive this class: "I press X and the ship never changes" and "F8 does nothing
 * in AI-ally mode". The pieces pinned here are the ones that were actually broken:
 * <ul>
 *   <li>{@code X} now means "next own hull" and no longer decelerate, with {@code F8}/{@code ]}
 *       (forward) and {@code [} (back) as aliases;</li>
 *   <li>one physical press is one request, whichever pass noticed it (pre-core hook, frame events,
 *       polling) — the switch key is read in the pre-core pass because Starsector's own controls
 *       run on the same events afterwards;</li>
 *   <li>the client sends {@code EVT_PILOT_SWITCH} for a pilot and steps its own camera for an
 *       observer (and for a client with no seat yet);</li>
 *   <li>the authority moves the seat on that request, and falls back to the allied hulls of the same
 *       side when the client's own fleet cannot give it a second ship.</li>
 * </ul>
 */
class CoopShipSwitchTest {

    private static final String BATTLE = "battle-switch-1";
    private static final String GUEST = "guest-1";

    // ---- the key --------------------------------------------------------------------------------

    @Test
    void xIsTheDefaultSwitchKeyAndTheOldAliasesStillWork() {
        assertEquals(CoopShipSwitchKey.NEXT, CoopShipSwitchKey.deltaForKey(Keyboard.KEY_X),
                "X is the default the player reaches for");
        assertEquals(CoopShipSwitchKey.NEXT, CoopShipSwitchKey.deltaForKey(Keyboard.KEY_F8),
                "F8 is kept as an alias");
        assertEquals(CoopShipSwitchKey.NEXT, CoopShipSwitchKey.deltaForKey(Keyboard.KEY_RBRACKET));
        assertEquals(CoopShipSwitchKey.PREVIOUS, CoopShipSwitchKey.deltaForKey(Keyboard.KEY_LBRACKET));
        assertEquals(0, CoopShipSwitchKey.deltaForKey(Keyboard.KEY_S),
                "S is still the decelerate key: X must not take that job back");
        assertEquals(0, CoopShipSwitchKey.deltaForKey(Keyboard.KEY_W));
        assertEquals("X", CoopShipSwitchKey.nameOf(Keyboard.KEY_X));
        assertEquals("[", CoopShipSwitchKey.nameOf(Keyboard.KEY_LBRACKET));
        assertTrue(CoopShipSwitchKey.isSwitchKey(Keyboard.KEY_X));
        assertFalse(CoopShipSwitchKey.isSwitchKey(Keyboard.KEY_V));
    }

    // ---- the capture ----------------------------------------------------------------------------

    @Test
    void anXPressIsOneSwitchRequestAndIsNotADecelerateAnyMore() {
        CoopCombatInputCapture capture = new CoopCombatInputCapture();
        FakeShip ship = new FakeShip("mem-1", 0, 5_000f);

        CoopCombatInputCapture.CaptureResult result = capture.capture(
                engineOf(List.of(ship.proxy)), BATTLE, ship.proxy, 7,
                List.of(keyDown(Keyboard.KEY_X)), 1_000L);

        assertEquals(CoopShipSwitchKey.NEXT, result.shipSwitchDelta(),
                "X must ask for the next own hull");
        assertEquals(0, result.input().commandMask() & CoopCombatNetCodec.CMD_DECEL,
                "and it must not brake the hull: that double binding is what hid the bug");
    }

    @Test
    void thePreCorePassAloneAlreadyAsksForTheSwitchAndOnlyOnce() {
        CoopCombatInputCapture capture = new CoopCombatInputCapture();
        FakeShip ship = new FakeShip("mem-1", 0, 5_000f);

        // The pre-core hook runs before vanilla's controls on the same frame's events.
        capture.preCoreInput(ship.proxy, List.of(keyDown(Keyboard.KEY_X)), false);

        CoopCombatInputCapture.CaptureResult first = capture.capture(
                engineOf(List.of(ship.proxy)), BATTLE, ship.proxy, 7, List.of(), 1_000L);
        assertEquals(CoopShipSwitchKey.NEXT, first.shipSwitchDelta(),
                "a press seen only by the pre-core pass must still switch");

        CoopCombatInputCapture.CaptureResult second = capture.capture(
                engineOf(List.of(ship.proxy)), BATTLE, ship.proxy, 7, List.of(), 1_016L);
        assertEquals(0, second.shipSwitchDelta(), "a held queue entry is not a second press");
    }

    @Test
    void theSamePressIsNotCountedTwiceWhenTheEventListSeesItToo() {
        CoopCombatInputCapture capture = new CoopCombatInputCapture();
        FakeShip ship = new FakeShip("mem-1", 0, 5_000f);

        capture.preCoreInput(ship.proxy, List.of(keyDown(Keyboard.KEY_X)), false);
        CoopCombatInputCapture.CaptureResult result = capture.capture(
                engineOf(List.of(ship.proxy)), BATTLE, ship.proxy, 7,
                List.of(keyDown(Keyboard.KEY_X)), 1_000L);

        assertEquals(CoopShipSwitchKey.NEXT, result.shipSwitchDelta(),
                "one physical press is one request, not one per input path");
    }

    @Test
    void theBracketAliasesKeepTheirDirection() {
        CoopCombatInputCapture capture = new CoopCombatInputCapture();
        FakeShip ship = new FakeShip("mem-1", 0, 5_000f);

        assertEquals(CoopShipSwitchKey.NEXT, capture.capture(
                engineOf(List.of(ship.proxy)), BATTLE, ship.proxy, 7,
                List.of(keyDown(Keyboard.KEY_RBRACKET)), 1_000L).shipSwitchDelta());
        assertEquals(CoopShipSwitchKey.PREVIOUS, capture.capture(
                engineOf(List.of(ship.proxy)), BATTLE, ship.proxy, 7,
                List.of(keyDown(Keyboard.KEY_LBRACKET)), 1_032L).shipSwitchDelta(),
                "[ steps back, so an overshoot is one press away");
    }

    // ---- the observer camera's rules --------------------------------------------------------------

    @Test
    void theObserverFocusStepsForwardAndBack() {
        int[] order = {3, 5, 9};
        assertEquals(3, CoopObserverFocus.stepFocusNetId(CoopObserverFocus.OVERVIEW, order, 1));
        assertEquals(5, CoopObserverFocus.stepFocusNetId(3, order, 1));
        assertEquals(CoopObserverFocus.OVERVIEW, CoopObserverFocus.stepFocusNetId(9, order, 1),
                "past the last hull is the wide shot, as before");
        assertEquals(9, CoopObserverFocus.stepFocusNetId(CoopObserverFocus.OVERVIEW, order, -1),
                "backwards from the wide shot lands on the last hull");
        assertEquals(3, CoopObserverFocus.stepFocusNetId(5, order, -1));
        assertEquals(CoopObserverFocus.OVERVIEW, CoopObserverFocus.stepFocusNetId(3, order, -1));
        assertEquals(CoopObserverFocus.OVERVIEW, CoopObserverFocus.stepFocusNetId(7, null, 1));
    }

    @Test
    void anArenaWithNothingOfItsOwnFallsBackToAlliedHullsAndThenToEveryHull() {
        // No owner tags and no team 0: the observer can still look at the fight.
        Map<Integer, String> owners = new LinkedHashMap<>();
        owners.put(2, "");
        owners.put(6, "");
        int[] everyHull = CoopObserverFocus.ownNetIds(GUEST, owners, Map.of(2, 1, 6, 1));
        assertEquals(2, everyHull.length, "the last resort is every hull in the arena");
        assertEquals(2, everyHull[0]);
        assertEquals(6, everyHull[1]);

        // A tagged own fleet is never widened by the fallback.
        Map<Integer, String> tagged = new LinkedHashMap<>();
        tagged.put(4, GUEST);
        tagged.put(6, "somebody-else");
        assertEquals(1, CoopObserverFocus.ownNetIds(GUEST, tagged, Map.of(4, 0, 6, 0)).length);
    }

    // ---- the client: pilot ------------------------------------------------------------------------

    @Test
    void theClientSendsASwitchRequestWhenXIsPressed() throws Exception {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(new CombatInit(BATTLE, 18_000f, 16_000f, "Host", GUEST, 7,
                List.of()), "host");
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, wire, "Alex");
        FakeShip seat = new FakeShip("mem-7", 0, 4_000f);
        ships(client).put(7, seat.proxy);

        client.onFrame(engineOf(List.of(seat.proxy)), 1f / 60f,
                List.of(keyDown(Keyboard.KEY_X)), 1_000L);

        List<CombatEvent> switches = pilotSwitches(wire);
        assertEquals(1, switches.size(), "one press, one request: " + wire.frames);
        assertEquals(CoopShipSwitchKey.NEXT, switches.get(0).argInt1());
        assertEquals(1, switches.get(0).argInt2(), "mode 1 means the value is a delta");
        assertEquals("", switches.get(0).playerId(), "1:1 traffic stays unaddressed");

        List<CoopMessages.Type> inputFrames = wire.framesOf(CoopMessages.Type.COMBAT_INPUT);
        assertEquals(1, inputFrames.size(), "the pilot still streams input");
    }

    @Test
    void theObserverClientStepsItsCameraWithXAndSendsNothing() throws Exception {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(new CombatInit(BATTLE, 18_000f, 16_000f, "Host", GUEST, 0,
                List.of(), true), "host");
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, wire, "Alex");
        FakeShip own = new FakeShip("mem-a", 0, 3_000f);
        FakeShip second = new FakeShip("mem-b", 0, 2_000f);
        ships(client).put(4, own.proxy);
        ships(client).put(9, second.proxy);
        teams(client).put(4, 0);
        teams(client).put(9, 0);

        client.onFrame(engineOf(List.of(own.proxy, second.proxy)), 1f / 60f,
                List.of(keyDown(Keyboard.KEY_X)), 1_000L);
        assertEquals(4, client.observerFocusNetId(),
                "the first press puts the camera on the first own hull");

        client.onFrame(engineOf(List.of(own.proxy, second.proxy)), 1f / 60f,
                List.of(keyDown(Keyboard.KEY_X)), 1_016L);
        assertEquals(9, client.observerFocusNetId(), "the second press walks forward");

        client.onFrame(engineOf(List.of(own.proxy, second.proxy)), 1f / 60f,
                List.of(keyDown(Keyboard.KEY_X)), 1_032L);
        assertEquals(CoopObserverFocus.OVERVIEW, client.observerFocusNetId(),
                "and past the last hull the camera goes back to the wide shot");

        assertTrue(wire.frames.isEmpty(),
                "an observer's camera is local: nothing it presses may reach the wire: " + wire.frames);
    }

    @Test
    void aPressSeenOnlyByThePreCorePassStillStepsTheObserverCamera() throws Exception {
        // The pre-core hook is where the frame's real key events are guaranteed to be visible; the
        // frame's own event list is the flaky source. This is the "F8 does nothing" path: the press
        // arrives in the pre-core pass and nowhere else.
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(new CombatInit(BATTLE, 18_000f, 16_000f, "Host", GUEST, 0,
                List.of(), true), "host");
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, wire, "Alex");
        FakeShip own = new FakeShip("mem-a", 0, 3_000f);
        ships(client).put(4, own.proxy);
        teams(client).put(4, 0);

        client.preCoreInput(List.of(keyDown(Keyboard.KEY_X)));
        client.onFrame(engineOf(List.of(own.proxy)), 1f / 60f, List.of(), 1_000L);

        assertEquals(4, client.observerFocusNetId(),
                "the press was seen by the pre-core pass only, and the camera still moved");
    }

    @Test
    void aSeatlessPilotArenaDrivesTheCameraAndSendsTheXPressToTheAuthority() throws Exception {
        // The seat-less INIT is the "AI-ally mode that shows the battle but does not listen" case:
        // observer=false, and until the late seat arrives there is no hull to fly. The camera is
        // still driven (so the battle is watchable) but the switch key belongs to the seat request:
        // the player needs a ship more than a different camera angle.
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.acceptClientInit(new CombatInit(BATTLE, 18_000f, 16_000f, "Host", GUEST, 0,
                List.of()), "host");
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatClient client = new CoopLiveCombatClient(session, wire, "Alex");
        FakeShip ally = new FakeShip("mem-a", 0, 3_000f);
        ships(client).put(4, ally.proxy);
        teams(client).put(4, 0);

        client.onFrame(engineOf(List.of(ally.proxy)), 1f / 60f,
                List.of(keyDown(Keyboard.KEY_X)), 1_000L);

        assertEquals(CoopObserverFocus.OVERVIEW, client.observerFocusNetId(),
                "a seat-less pilot's X press is not a camera step");
        assertEquals(1, pilotSwitches(wire).size(),
                "it is a request for a seat: " + wire.frames);
    }

    // ---- the authority ----------------------------------------------------------------------------

    @Test
    void aDeltaSwitchRequestMovesTheSeatToTheNextOwnHull() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner(GUEST, "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority =
                new CoopLiveCombatAuthority(session, wire, () -> 1_000L, "Host");
        FakeShip big = new FakeShip("mem-1", 0, 5_000f);
        FakeShip small = new FakeShip("mem-2", 0, 2_000f);
        List<ShipAPI> ships = List.of(big.proxy, small.proxy);
        Set<String> members = Set.of("mem-1", "mem-2");

        authority.onFrame(engineOf(ships), members, 1_000L);
        assertEquals(1, session.pilotedShipNetId(), "the biggest own hull is the first seat");

        session.enqueueEvent(new CombatEvent(BATTLE, CoopCombatNetCodec.EVT_PILOT_SWITCH,
                CoopShipSwitchKey.NEXT, 1, 0f, 0f, 0f, 0f, 0f, ""), GUEST);
        authority.onFrame(engineOf(ships), members, 1_100L);

        assertEquals(2, session.pilotedShipNetId(), "the seat moved to the other own hull");
        List<CombatEvent> switches = pilotSwitches(wire);
        assertEquals(1, switches.size(), "and the client was told: " + wire.frames);
        assertEquals(2, switches.get(0).argInt1());
    }

    @Test
    void aClientWhoseFleetWasNeverMatchedIsSeatedInAnAlliedHull() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner(GUEST, "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority =
                new CoopLiveCombatAuthority(session, wire, () -> 1_000L, "Host");
        FakeShip ally = new FakeShip("mem-host", 0, 5_000f);
        List<ShipAPI> ships = List.of(ally.proxy);

        // The mirror roster names a member the engine never deployed: nothing is the client's.
        authority.onFrame(engineOf(ships), Set.of("mem-never-deployed"), 1_000L);
        assertEquals(0, session.pilotedShipNetId(), "no own hull, no seat");

        session.enqueueEvent(new CombatEvent(BATTLE, CoopCombatNetCodec.EVT_PILOT_SWITCH,
                CoopShipSwitchKey.NEXT, 1, 0f, 0f, 0f, 0f, 0f, ""), GUEST);
        authority.onFrame(engineOf(ships), Set.of("mem-never-deployed"), 1_100L);

        assertEquals(1, session.pilotedShipNetId(),
                "the allied hull of the same side becomes the seat");
        assertEquals(1, pilotSwitches(wire).size(), "and the client is told which hull: " + wire.frames);
    }

    @Test
    void theHostsOwnHullIsNeverHandedToTheGuest() {
        CoopLiveCombatSession session = new CoopLiveCombatSession();
        session.armAuthorityForPartner(GUEST, "Alice");
        session.beginAuthorityBattle(BATTLE);
        RecordingTransport wire = new RecordingTransport();
        CoopLiveCombatAuthority authority =
                new CoopLiveCombatAuthority(session, wire, () -> 1_000L, "Host");
        FakeShip hostHull = new FakeShip("mem-host", 0, 5_000f);
        FakeShip guestHull = new FakeShip("mem-guest", 0, 2_000f);
        // The host is flying its own ship: the engine's player ship is that hull.
        CombatEngineAPI engine = engineOf(List.of(hostHull.proxy, guestHull.proxy), hostHull.proxy);
        List<ShipAPI> ships = List.of(hostHull.proxy, guestHull.proxy);
        Set<String> members = Set.of("mem-guest");

        authority.onFrame(engine, members, 1_000L);
        assertEquals(2, session.pilotedShipNetId(), "the guest is seated in its own hull");

        // A switch with no second own hull tries the allied tier, where the host's hull lives.
        session.enqueueEvent(new CombatEvent(BATTLE, CoopCombatNetCodec.EVT_PILOT_SWITCH,
                CoopShipSwitchKey.NEXT, 1, 0f, 0f, 0f, 0f, 0f, ""), GUEST);
        authority.onFrame(engine, members, 1_100L);

        assertEquals(2, session.pilotedShipNetId(),
                "the host's own hull is never taken away from it");
        assertTrue(pilotSwitches(wire).isEmpty(),
                "the refused switch produced no switch frame at all: " + wire.frames);
        CombatInit init = CoopCombatNetCodec.decodeInit(
                wire.of(CoopMessages.Type.COMBAT_INIT).get(0).body());
        assertNotNull(init);
        assertEquals(2, init.initialPilotNetId(),
                "the guest was seated in its own hull, not the host's");
    }

    // ---- fixtures -----------------------------------------------------------------------------------

    private static InputEventAPI keyDown(int key) {
        return (InputEventAPI) Proxy.newProxyInstance(
                CoopShipSwitchTest.class.getClassLoader(),
                new Class<?>[]{InputEventAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isKeyDownEvent" -> true;
                    case "isKeyUpEvent" -> false;
                    case "getEventValue" -> key;
                    case "isConsumed" -> false;
                    case "toString" -> "key-down:" + key;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static CombatEngineAPI engineOf(List<ShipAPI> ships) {
        return engineOf(ships, null);
    }

    private static CombatEngineAPI engineOf(List<ShipAPI> ships, ShipAPI playerShip) {
        List<ShipAPI> mutable = new ArrayList<>(ships);
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CoopShipSwitchTest.class.getClassLoader(),
                new Class<?>[]{CombatEngineAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getShips" -> mutable;
                    case "getMapWidth" -> 18_000f;
                    case "getMapHeight" -> 16_000f;
                    case "isPaused" -> false;
                    case "getPlayerShip" -> playerShip;
                    case "getViewport" -> null;
                    case "getCombatUI" -> null;
                    case "getFleetManager" -> null;
                    case "getObjectives" -> null;
                    case "getProjectiles" -> null;
                    case "toString" -> "engine";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, ShipAPI> ships(CoopLiveCombatClient client) throws Exception {
        return (Map<Integer, ShipAPI>) field(client, "shipsByNetId");
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, Integer> teams(CoopLiveCombatClient client) throws Exception {
        return (Map<Integer, Integer>) field(client, "teamByNetId");
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = CoopLiveCombatClient.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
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

    /** A hull that answers both discovery (authority) and input capture (client). */
    private static final class FakeShip {
        final String memberId;
        final int owner;
        final float maxHp;
        final ShipAPI proxy;
        boolean alive = true;
        boolean fighter;
        final List<String> commands = new ArrayList<>();
        Object attachedAi;

        FakeShip(String memberId, int owner, float maxHp) {
            this.memberId = memberId;
            this.owner = owner;
            this.maxHp = maxHp;
            FleetMemberAPI member = (FleetMemberAPI) Proxy.newProxyInstance(
                    CoopShipSwitchTest.class.getClassLoader(),
                    new Class<?>[]{FleetMemberAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getId" -> memberId;
                        case "toString" -> "member-" + memberId;
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
            this.proxy = (ShipAPI) Proxy.newProxyInstance(
                    CoopShipSwitchTest.class.getClassLoader(),
                    new Class<?>[]{ShipAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getFleetMember" -> member;
                        case "getFleetMemberId" -> memberId;
                        case "getOwner" -> owner;
                        case "isFighter" -> fighter;
                        case "isStationModule" -> false;
                        case "getParentStation" -> null;
                        case "isAlive" -> alive;
                        case "isHulk" -> !alive;
                        case "isRetreating" -> false;
                        case "isPhased" -> false;
                        case "isHoldFire" -> false;
                        case "controlsLocked" -> false;
                        case "getHitpoints", "getMaxHitpoints" -> maxHp;
                        case "getCurrentCR" -> 0.7f;
                        case "getName" -> "ISS " + memberId;
                        case "getVariant" -> null;
                        case "getHullSpec" -> null;
                        case "getShield" -> null;
                        case "getPhaseCloak" -> null;
                        case "getSystem" -> null;
                        case "getWeaponGroupsCopy" -> null;
                        case "getAllWeapons" -> List.of();
                        case "getMouseTarget" -> null;
                        case "getLocation" -> new Vector2f(0f, 0f);
                        case "getVelocity" -> new Vector2f(0f, 0f);
                        case "getFacing" -> 0f;
                        case "giveCommand" -> {
                            commands.add(((com.fs.starfarer.api.combat.ShipCommand) args[0]).name());
                            yield null;
                        }
                        case "blockCommandForOneFrame" -> null;
                        case "setShipAI" -> {
                            attachedAi = args[0];
                            yield null;
                        }
                        case "resetDefaultAI" -> null;
                        case "toString" -> "ship-" + memberId;
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
        }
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
        public void sendTcp(String peerId, CoopMessages.Type type, String body) {
            frames.add(new Frame(type, body));
        }

        @Override
        public void sendUdp(CoopMessages.Type type, String body, long nowMillis) {
            frames.add(new Frame(type, body));
        }

        @Override
        public void sendUdp(String peerId, CoopMessages.Type type, String body, long nowMillis) {
            frames.add(new Frame(type, body));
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

        List<CoopMessages.Type> framesOf(CoopMessages.Type type) {
            return of(type).stream().map(Frame::type).toList();
        }
    }
}
