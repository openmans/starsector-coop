package coop.combat.live;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import coop.combat.live.CoopCombatNetCodec.PilotInput;
import org.junit.jupiter.api.Test;
import org.lwjgl.input.Keyboard;
import org.lwjgl.util.vector.Vector2f;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Weapon groups in a live battle: the number keys and Ctrl+number, from the pilot's keyboard to the
 * group the authority fires.
 *
 * <p>The live report was "it only fires the one group that was selected by default, switching does
 * nothing, and autofire on/off does nothing either". The piloted hull in a puppet arena is
 * {@code engine.getPlayerShip()}, so vanilla's own {@code controlPlayerShip} applies the number keys
 * to it ({@code SELECT_GROUP}) and Ctrl+number ({@code TOGGLE_AUTOFIRE}) and <em>consumes</em> those
 * events before the capture reads them. The capture used to take both values only from unconsumed
 * events, so the packet carried group 0 and the seat-time mask forever.
 *
 * <p>Pinned here:
 * <ul>
 *   <li>the packet reports the hull's own selected group and autofire mask (what the player just
 *       did), not a value remembered at seat time;</li>
 *   <li>a press vanilla did not apply (paused battle, locked controls) is still carried, once;</li>
 *   <li>a press vanilla did apply is not applied a second time (a toggle would flip back);</li>
 *   <li>the authority selects the group it was told and fires it, and re-selects a group the hull
 *       lost when it was re-grouped.</li>
 * </ul>
 */
class CoopWeaponGroupsTest {

    private static final String BATTLE = "battle-groups";
    private static final int SEAT = 7;

    // ---- pure decisions -------------------------------------------------------------------------

    @Test
    void theGroupIndexIsTheHullsOwnSelectedGroupApi() {
        Puppet puppet = new Puppet(3);
        List<WeaponGroupAPI> groups = puppet.groups();

        assertEquals(0, CoopCombatInputCapture.groupIndexOf(groups.get(0), groups));
        assertEquals(2, CoopCombatInputCapture.groupIndexOf(groups.get(2), groups));
        assertEquals(-1, CoopCombatInputCapture.groupIndexOf(null, groups), "nothing selected is -1");
        assertEquals(-1, CoopCombatInputCapture.groupIndexOf(groups.get(0), null));
        assertEquals(-1, CoopCombatInputCapture.groupIndexOf(groups.get(0), List.of()),
                "a hull with no groups has no index");
        assertEquals(-1, CoopCombatInputCapture.groupIndexOf(new Puppet(1).groups().get(0), groups),
                "a group from another hull is not ours to name");
    }

    @Test
    void theAutofireMaskIsSevenBitsOfGroupFlags() {
        Puppet puppet = new Puppet(4);
        puppet.group(0).autofiring = true;
        puppet.group(2).autofiring = true;

        assertEquals(0b0101, CoopCombatInputCapture.autofireMaskOf(puppet.groups()));
        assertEquals(0, CoopCombatInputCapture.autofireMaskOf(new Puppet(2).groups()));
        assertEquals(-1, CoopCombatInputCapture.autofireMaskOf(null), "an unreadable hull is -1, not 0");
    }

    @Test
    void theMaskLogLineNamesTheBitsAndTheGroups() {
        assertEquals("0b0000101 (0,2)", CoopCombatInputCapture.describeMask(0b101));
        assertEquals("0b0000000 (none)", CoopCombatInputCapture.describeMask(0));
        assertEquals("0b1111111 (0,1,2,3,4,5,6)", CoopCombatInputCapture.describeMask(0x7F));
    }

    // ---- the client: what goes in the packet -----------------------------------------------------

    @Test
    void thePacketCarriesTheGroupThePuppetHasSelected() {
        CoopCombatInputCapture capture = new CoopCombatInputCapture();
        Puppet puppet = new Puppet(4);
        puppet.select(2);

        PilotInput sent = capture(engine(), capture, puppet, List.of(), 1_000L);

        assertEquals(2, sent.selectedGroup(),
                "the hull is the player ship: vanilla already put the pilot's choice on it, and that"
                        + " is what the authority has to hear");
    }

    @Test
    void thePacketCarriesThePuppetsAutofireFlags() {
        CoopCombatInputCapture capture = new CoopCombatInputCapture();
        Puppet puppet = new Puppet(3);
        puppet.group(0).autofiring = true;
        puppet.group(2).autofiring = true;

        PilotInput sent = capture(engine(), capture, puppet, List.of(), 1_000L);

        assertEquals(0b101, sent.autofireMask());
    }

    @Test
    void aGroupPressVanillaAppliedIsNotAppliedTwice() {
        CoopCombatInputCapture capture = new CoopCombatInputCapture();
        Puppet puppet = new Puppet(4);
        puppet.select(0);
        capture(engine(), capture, puppet, List.of(), 1_000L); // baseline: group 0

        // The player presses "3" and vanilla did its job: the hull is already on group 2, and the
        // event is consumed by the time the frame's list reaches the capture.
        puppet.select(2);
        int commandsBefore = puppet.commands.size();
        PilotInput sent = capture(engine(), capture, puppet, List.of(), 1_016L);

        assertEquals(2, sent.selectedGroup());
        assertEquals(commandsBefore, puppet.commands.size(),
                "vanilla already selected it; a second SELECT_GROUP from us is noise");
    }

    @Test
    void aGroupPressVanillaCouldNotApplyIsStillSent() {
        CoopCombatInputCapture capture = new CoopCombatInputCapture();
        Puppet puppet = new Puppet(4);
        puppet.select(0);
        capture(engine(), capture, puppet, List.of(), 1_000L);

        // The battle is paused, or the hull's controls are still locked: vanilla issues nothing, the
        // hull stays on group 0. The pre-core pass saw the key, and the press must not be lost.
        capture.preCoreInput(puppet.proxy, List.of(keyDown(Keyboard.KEY_3, false)), false);
        PilotInput sent = capture(engine(), capture, puppet, List.of(), 1_016L);

        assertEquals(2, sent.selectedGroup(), "KEY_3 is the third group, zero-based");
        assertTrue(puppet.commands.contains(ShipCommand.SELECT_GROUP),
                "the local hull follows the same group, so the HUD highlight is truthful");
    }

    @Test
    void aCtrlNumberTogglesTheBitExactlyOnce() {
        CoopCombatInputCapture capture = new CoopCombatInputCapture();
        Puppet puppet = new Puppet(3);
        puppet.group(0).autofiring = true;
        capture(engine(), capture, puppet, List.of(), 1_000L); // baseline mask 0b001

        capture.preCoreInput(puppet.proxy, List.of(keyDown(Keyboard.KEY_2, true)), false);
        PilotInput first = capture(engine(), capture, puppet, List.of(), 1_016L);
        assertEquals(0b011, first.autofireMask(), "Ctrl+2 turns group 1 on");
        assertTrue(puppet.group(1).autofiring, "and the local hull agrees");

        PilotInput second = capture(engine(), capture, puppet, List.of(), 1_032L);
        assertEquals(0b011, second.autofireMask(),
                "no events, no change: the mask must not drift on its own");
    }

    @Test
    void aCtrlNumberVanillaAppliedIsNotFlippedBack() {
        CoopCombatInputCapture capture = new CoopCombatInputCapture();
        Puppet puppet = new Puppet(3);
        puppet.group(0).autofiring = true;
        capture(engine(), capture, puppet, List.of(), 1_000L);

        // Vanilla applied Ctrl+2 to the hull (group 1 is now autofiring) before the capture runs.
        // The press is still queued from the pre-core pass: flipping it again would turn it back off.
        puppet.group(1).autofiring = true;
        capture.preCoreInput(puppet.proxy, List.of(keyDown(Keyboard.KEY_2, true)), false);
        PilotInput sent = capture(engine(), capture, puppet, List.of(), 1_016L);

        assertEquals(0b011, sent.autofireMask(),
                "one press, one change: vanilla's toggle is the change");
        assertEquals(0, puppet.group(1).toggleOnCalls + puppet.group(1).toggleOffCalls,
                "the capture must not touch a group vanilla already toggled");
    }

    @Test
    void aRepeatedCaptureOfTheSameHullStateSendsTheSameValues() {
        CoopCombatInputCapture capture = new CoopCombatInputCapture();
        Puppet puppet = new Puppet(3);
        puppet.select(1);
        puppet.group(1).autofiring = true;

        PilotInput first = capture(engine(), capture, puppet, List.of(), 1_000L);
        PilotInput second = capture(engine(), capture, puppet, List.of(), 1_016L);
        PilotInput third = capture(engine(), capture, puppet, List.of(), 1_032L);

        assertEquals(first.selectedGroup(), second.selectedGroup());
        assertEquals(second.selectedGroup(), third.selectedGroup());
        assertEquals(first.autofireMask(), third.autofireMask());
    }

    @Test
    void theCommandUiIsNotAWeaponGroupSelector() {
        CoopCombatInputCapture capture = new CoopCombatInputCapture();
        Puppet puppet = new Puppet(3);
        puppet.select(1);
        capture(engine(), capture, puppet, List.of(), 1_000L);

        // With the command UI open the number keys are fleet orders: nothing may be noted, and the
        // packet keeps the hull's own state.
        capture.preCoreInput(puppet.proxy, List.of(keyDown(Keyboard.KEY_3, false)), true);
        PilotInput sent = capture(engine(), capture, puppet, List.of(), 1_016L);

        assertEquals(1, sent.selectedGroup());
    }

    @Test
    void aSeatlessClientStillSendsAWellFormedPacket() {
        CoopCombatInputCapture capture = new CoopCombatInputCapture();

        PilotInput sent = capture(engine(), capture, null, List.of(), 1_000L);

        assertEquals(0, sent.selectedGroup());
        assertEquals(0, sent.autofireMask());
    }

    // ---- the authority: which group it selects and fires ----------------------------------------

    @Test
    void theAuthoritySelectsAndFiresTheGroupTheClientChose() {
        RecordingShip ship = new RecordingShip(3);
        FakeGroup group2 = ship.group(2);
        group2.autofiring = true;
        CoopRemotePilotShipAI ai = ai(ship, () -> 0L);

        ai.applyInput(input(CoopCombatNetCodec.CMD_FIRE, 2, 0b100));

        assertEquals(List.of(ShipCommand.SELECT_GROUP), ship.selectCommands(),
                "Ship.fire() advances only the hull's selected group, so the choice has to be made");
        assertEquals(2, ship.lastSelectIndex);
        assertFalse(group2.autofiring, "the trigger frees its group from autofire to fire it manually");
        assertEquals(1, group2.toggleOffCalls);
        assertTrue(ship.commands.contains(ShipCommand.FIRE), "the shot itself: " + ship.commands);
    }

    @Test
    void theAuthorityReassertsASelectedGroupTheHullLost() {
        long[] now = {0L};
        RecordingShip ship = new RecordingShip(3);
        CoopRemotePilotShipAI ai = ai(ship, () -> now[0]);
        ship.selectedApi = ship.group(2).proxy;

        ai.applyInput(input(CoopCombatNetCodec.CMD_FIRE, 2, 0));
        assertEquals(1, ship.selectCommands().size(), "the first packet selects the group");

        // A destroyed weapon re-grouped the hull and cleared its selection: Ship.fire() would now
        // advance nothing at all, and the trigger would silently do nothing for the rest of the fight.
        ship.selectedApi = null;
        now[0] = 1_000L;
        ai.applyInput(input(CoopCombatNetCodec.CMD_FIRE, 2, 0));

        assertEquals(2, ship.selectCommands().size(),
                "a lost selection is re-asserted while the trigger is held: " + ship.commands);
        assertEquals(2, ship.lastSelectIndex);
    }

    @Test
    void theAuthorityDoesNotReassertEveryFrame() {
        long[] now = {0L};
        RecordingShip ship = new RecordingShip(3);
        CoopRemotePilotShipAI ai = ai(ship, () -> now[0]);
        ship.selectionSticks = false;
        ship.selectedApi = null; // the hull never accepts the selection

        ai.applyInput(input(CoopCombatNetCodec.CMD_FIRE, 1, 0));
        now[0] = 100L;
        ai.applyInput(input(CoopCombatNetCodec.CMD_FIRE, 1, 0));
        now[0] = 200L;
        ai.applyInput(input(CoopCombatNetCodec.CMD_FIRE, 1, 0));

        assertEquals(1, ship.selectCommands().size(),
                "one command per GROUP_REASSERT_MILLIS, not one per 60 Hz frame: " + ship.commands);
    }

    @Test
    void theAuthorityAppliesTheAutofireMaskToEveryGroupButTheTriggers() {
        RecordingShip ship = new RecordingShip(3);
        FakeGroup group0 = ship.group(0);
        FakeGroup group1 = ship.group(1);
        CoopRemotePilotShipAI ai = ai(ship, () -> 0L);

        // Group 1 is the pilot's choice and the trigger is held; group 0 has to go on, group 1 has
        // to stay manual while the trigger owns it.
        ai.applyInput(input(CoopCombatNetCodec.CMD_FIRE, 1, 0b001));

        assertTrue(group0.autofiring, "the client's mask still reaches the groups the trigger does not own");
        assertFalse(group1.autofiring, "the trigger owns group 1");
    }

    @Test
    void theTriggerFollowsAGroupSwitch() {
        RecordingShip ship = new RecordingShip(3);
        FakeGroup group0 = ship.group(0);
        FakeGroup group2 = ship.group(2);
        group0.autofiring = true;
        group2.autofiring = true;
        CoopRemotePilotShipAI ai = ai(ship, () -> 0L);

        ai.applyInput(input(CoopCombatNetCodec.CMD_FIRE, 0, 0b101));
        assertFalse(group0.autofiring, "group 0 is freed while the trigger holds it");

        ai.applyInput(input(CoopCombatNetCodec.CMD_FIRE, 2, 0b101));
        assertTrue(group0.autofiring, "the group the pilot left gets its autofire back");
        assertFalse(group2.autofiring, "and the new one is freed");
        assertEquals(2, ship.lastSelectIndex, "the hull fires the group the pilot just chose");
    }

    // ---- fixtures --------------------------------------------------------------------------------

    private static CoopRemotePilotShipAI ai(RecordingShip ship, java.util.function.LongSupplier clock) {
        return new CoopRemotePilotShipAI(ship.proxy, SEAT, new CoopLiveCombatSession(), clock);
    }

    private static PilotInput input(int mask, int selectedGroup, int autofireMask) {
        return new PilotInput(BATTLE, 1, SEAT, mask, 500f, 250f, selectedGroup, autofireMask);
    }

    private static PilotInput capture(CombatEngineAPI engine, CoopCombatInputCapture capture,
                                      Puppet puppet, List<com.fs.starfarer.api.input.InputEventAPI> events,
                                      long nowMillis) {
        return capture.capture(engine, BATTLE, puppet == null ? null : puppet.proxy, SEAT, events,
                nowMillis).input();
    }

    /** The client's hull: a player ship whose weapon groups are the only interesting part. */
    private static final class Puppet implements InvocationHandler {
        final List<FakeGroup> groups = new ArrayList<>();
        final List<ShipCommand> commands = new ArrayList<>();
        final ShipAPI proxy;
        WeaponGroupAPI selected;
        /** The API a hull reports; null mirrors "the engine cleared the selection". */
        WeaponGroupAPI selectedApi;

        Puppet(int groupCount) {
            for (int i = 0; i < groupCount; i++) {
                groups.add(new FakeGroup());
            }
            this.proxy = (ShipAPI) Proxy.newProxyInstance(
                    CoopWeaponGroupsTest.class.getClassLoader(),
                    new Class<?>[]{ShipAPI.class}, this);
        }

        FakeGroup group(int index) {
            return groups.get(index);
        }

        List<WeaponGroupAPI> groups() {
            List<WeaponGroupAPI> out = new ArrayList<>(groups.size());
            for (FakeGroup g : groups) {
                out.add(g.proxy);
            }
            return out;
        }

        void select(int index) {
            selected = groups().get(index);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
            return switch (method.getName()) {
                case "getWeaponGroupsCopy" -> groups();
                case "getSelectedGroupAPI" -> selected;
                case "giveCommand" -> {
                    commands.add((ShipCommand) args[0]);
                    if (args[0] == ShipCommand.SELECT_GROUP && args[2] != null) {
                        int index = (Integer) args[2];
                        if (index >= 0 && index < groups.size()) {
                            selected = groups().get(index);
                        }
                    }
                    yield null;
                }
                case "getShield" -> null;
                case "getPhaseCloak" -> null;
                case "getSystem" -> null;
                case "isAlive" -> true;
                case "isHulk" -> false;
                case "getLocation" -> new Vector2f(0f, 0f);
                case "getMouseTarget" -> new Vector2f(500f, 250f);
                case "getFacing" -> 0f;
                case "getHullSpec" -> null;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                case "toString" -> "puppet";
                default -> defaultValue(method.getReturnType());
            };
        }
    }

    /** One weapon group: only the autofire switch matters here. */
    private static final class FakeGroup implements InvocationHandler {
        final WeaponGroupAPI proxy;
        boolean autofiring;
        int toggleOnCalls;
        int toggleOffCalls;

        FakeGroup() {
            this.proxy = (WeaponGroupAPI) Proxy.newProxyInstance(
                    CoopWeaponGroupsTest.class.getClassLoader(),
                    new Class<?>[]{WeaponGroupAPI.class}, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
            return switch (method.getName()) {
                case "isAutofiring" -> autofiring;
                case "toggleOn" -> {
                    autofiring = true;
                    toggleOnCalls++;
                    yield null;
                }
                case "toggleOff" -> {
                    autofiring = false;
                    toggleOffCalls++;
                    yield null;
                }
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                case "toString" -> "group(" + autofiring + ")";
                default -> defaultValue(method.getReturnType());
            };
        }
    }

    /** The authority's hull: command list, weapon groups, and the selected group it reports. */
    private static final class RecordingShip implements InvocationHandler {
        final List<ShipCommand> commands = new ArrayList<>();
        final List<FakeGroup> groups = new ArrayList<>();
        final Vector2f mouseTarget = new Vector2f(500f, 250f);
        final ShipAPI proxy;
        WeaponGroupAPI selectedApi;
        int lastSelectIndex = -1;
        /** Whether the hull keeps the selection a command asks for (a re-grouped hull does not). */
        boolean selectionSticks = true;

        RecordingShip(int groupCount) {
            for (int i = 0; i < groupCount; i++) {
                groups.add(new FakeGroup());
            }
            this.proxy = (ShipAPI) Proxy.newProxyInstance(
                    CoopWeaponGroupsTest.class.getClassLoader(),
                    new Class<?>[]{ShipAPI.class}, this);
        }

        FakeGroup group(int index) {
            return groups.get(index);
        }

        List<ShipCommand> selectCommands() {
            List<ShipCommand> out = new ArrayList<>();
            for (ShipCommand c : commands) {
                if (c == ShipCommand.SELECT_GROUP) {
                    out.add(c);
                }
            }
            return out;
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
            return switch (method.getName()) {
                case "giveCommand" -> {
                    commands.add((ShipCommand) args[0]);
                    if (args[0] == ShipCommand.SELECT_GROUP) {
                        lastSelectIndex = (Integer) args[2];
                        if (selectionSticks) {
                            selectedApi = groups.get(lastSelectIndex).proxy;
                        }
                    }
                    yield null;
                }
                case "getWeaponGroupsCopy" -> {
                    List<WeaponGroupAPI> out = new ArrayList<>();
                    for (FakeGroup g : groups) {
                        out.add(g.proxy);
                    }
                    yield out;
                }
                case "getSelectedGroupAPI" -> selectedApi;
                case "getSelectedGroup" -> null;
                case "getMouseTarget" -> mouseTarget;
                case "getLocation" -> new Vector2f(0f, 0f);
                case "getFacing" -> 0f;
                case "getShield" -> null;
                case "getPhaseCloak" -> null;
                case "isAlive" -> true;
                case "isHulk" -> false;
                case "getHullSpec" -> null;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                case "toString" -> "recordingShip";
                default -> defaultValue(method.getReturnType());
            };
        }
    }

    private static CombatEngineAPI engine() {
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CoopWeaponGroupsTest.class.getClassLoader(),
                new Class<?>[]{CombatEngineAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getViewport" -> null;
                    case "getCombatUI" -> null;
                    case "isPaused" -> false;
                    case "getPlayerShip" -> null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "engine";
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static com.fs.starfarer.api.input.InputEventAPI keyDown(int key, boolean ctrl) {
        return (com.fs.starfarer.api.input.InputEventAPI) Proxy.newProxyInstance(
                CoopWeaponGroupsTest.class.getClassLoader(),
                new Class<?>[]{com.fs.starfarer.api.input.InputEventAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isKeyDownEvent" -> true;
                    case "isKeyUpEvent" -> false;
                    case "getEventValue" -> key;
                    case "isConsumed" -> false;
                    case "isCtrlDown" -> ctrl;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "key-down:" + key + (ctrl ? "+ctrl" : "");
                    default -> defaultValue(method.getReturnType());
                });
    }

    @Test
    void theFixturesBehaveConsistently() {
        Puppet puppet = new Puppet(2);
        puppet.select(1);
        assertEquals(puppet.group(1).proxy, puppet.proxy.getSelectedGroupAPI());
        assertNull(new Puppet(1).proxy.getSelectedGroupAPI());
        assertEquals(2, puppet.proxy.getWeaponGroupsCopy().size());

        RecordingShip ship = new RecordingShip(2);
        ship.proxy.giveCommand(ShipCommand.SELECT_GROUP, null, 1);
        assertEquals(ship.group(1).proxy, ship.proxy.getSelectedGroupAPI());
        assertEquals(1, ship.lastSelectIndex);
    }
}
