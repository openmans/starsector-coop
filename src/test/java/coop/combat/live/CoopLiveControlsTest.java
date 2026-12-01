package coop.combat.live;

import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import com.fs.starfarer.api.fleet.CrewCompositionAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.RepairTrackerAPI;
import coop.combat.live.CoopCombatNetCodec.PilotInput;
import coop.ui.CoopUiLang;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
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
 * The live cockpit: what the client's own hull is allowed to do, and how the authority turns the
 * remote pilot's trigger into shots.
 *
 * <p>Both halves of the 0.4.1 report are pinned here:
 * <ul>
 *   <li>"controls locked, I cannot shoot": a puppet hull is instantiated from a crew-less fleet
 *       member, so vanilla marks it not-ready-for-battle and drops every key; and</li>
 *   <li>"the trigger does nothing": a deployed group is autofiring, and vanilla only fires an
 *       autofiring group manually on the player's own hull, never on an AI-driven one.</li>
 * </ul>
 */
class CoopLiveControlsTest {

    private static final String BATTLE = "battle-controls";

    @AfterEach
    void resetLanguage() {
        CoopUiLang.resetForTests();
    }

    // ---- client: the cockpit of the piloted hull ------------------------------------------------

    @Test
    void onlyTheSeatedHullIsTheOneThePlayerFlies() {
        assertTrue(CoopPilotCockpit.isPilotHull(5, 5));
        assertFalse(CoopPilotCockpit.isPilotHull(5, 6), "another player's hull is not ours to open");
        assertFalse(CoopPilotCockpit.isPilotHull(0, 0),
                "seat 0 means \"no ship of ours in this arena\" - the observer case, not hull zero");
        assertFalse(CoopPilotCockpit.isPilotHull(0, 5), "a seat-less arena has no cockpit to open");
    }

    @Test
    void holdFireIsIssuedOnlyWhileTheFlagIsDown() {
        assertTrue(CoopPilotCockpit.needsHoldFireCommand(true, false, false));
        assertFalse(CoopPilotCockpit.needsHoldFireCommand(true, false, true),
                "HOLD_FIRE is a toggle in Ship.advance: a second issue would re-arm the puppet");
        assertFalse(CoopPilotCockpit.needsHoldFireCommand(false, false, false), "a dead hull has no guns");
        assertFalse(CoopPilotCockpit.needsHoldFireCommand(true, true, false), "nor does a hulk");
    }

    @Test
    void theLocalHullIsDeniedExactlyTheCommandsTheAuthorityAlreadyOwns() {
        ShipCommand[] blocked = CoopPilotCockpit.localBlockedCommands();
        assertEquals(3, blocked.length);
        assertEquals(ShipCommand.FIRE, blocked[0]);
        assertEquals(ShipCommand.USE_SELECTED_GROUP, blocked[1],
                "the two commands a mouse press turns into a local shot");
        assertEquals(ShipCommand.TOGGLE_SHIELD_OR_PHASE_CLOAK, blocked[2],
                "and the one vanilla's RMB turns into a local shield flip: the capture owns that"
                        + " press, and two flips from one click is the 0.4.2 'shield does not come up'"
                        + " report");
    }

    @Test
    void theHudLineSaysThereAreNoCommandPointsOnThisSide() {
        String en = CoopPilotCockpit.pilotStatusLine("ISS Apogee", "");
        assertTrue(en.contains("ISS Apogee"), en);
        assertTrue(en.contains("command points"), "the false zero has to be explained, not ignored: " + en);
        assertTrue(en.contains("host"), en);
        assertTrue(en.contains("[F8]"), en);

        CoopUiLang.setRussian(true);
        String ru = CoopPilotCockpit.pilotStatusLine("ИСС Апогей", " (Пауза: Banan)");
        assertTrue(ru.contains("ИСС Апогей"), ru);
        assertTrue(ru.contains("командования"), ru);
        assertTrue(ru.contains("хост"), ru);
        assertTrue(ru.endsWith(" (Пауза: Banan)"), "the pause suffix belongs at the end: " + ru);
    }

    @Test
    void aPilotWithoutAHullIsNotCalledAnObserver() {
        String line = CoopPilotCockpit.pilotStatusLine("", "");
        assertTrue(line.contains("ship not here yet"), line);
        assertFalse(line.contains("Observer"), "a pilot waiting for its hull is not watching the battle: " + line);
    }

    @Test
    void aProjectedHullIsGivenACrewAndADeployableCr() {
        // canBeDeployedForCombat() is crew >= 5% and CR >= noDeployCRPercent: a fresh member has
        // neither, and the engine then locks its controls for good.
        ProjectedMember member = new ProjectedMember(20f);

        CoopLiveCombatClient.prepareProjectionMember(member.proxy, 0.35f);

        assertEquals(20f, member.crew, 0.001f, "a projected hull needs a full crew or it is 'not ready'");
        assertEquals(0.35f, member.cr, 0.001f, "and the streamed CR, not a zero that reads as fielded under strength");
    }

    @Test
    void aProjectedHullWithNoCrStillInstantiatesAboveTheThreshold() {
        ProjectedMember member = new ProjectedMember(10f);

        CoopLiveCombatClient.prepareProjectionMember(member.proxy, 0f);

        assertEquals(10f, member.crew, 0.001f);
        assertEquals(0.1f, member.cr, 0.001f, "the floor keeps a wrecked hull out of the sub-deployment penalties");

        CoopLiveCombatClient.prepareProjectionMember(null, 0.5f); // must not throw
    }

    // ---- authority: the trigger owns its group while it is held ---------------------------------

    @Test
    void holdingTheTriggerTakesAnAutofiringGroupOutOfAutofire() {
        CoopManualFireOverride trigger = new CoopManualFireOverride();

        CoopManualFireOverride.Step engaged = trigger.tick(true, 0, true);
        assertEquals(0, engaged.groupToTurnOff(), "an autofiring group has to be freed before it can fire manually");
        assertEquals(-1, engaged.groupToTurnOn());
        assertEquals(0, trigger.group());
        assertTrue(trigger.owns(0));

        CoopManualFireOverride.Step held = trigger.tick(true, 0, false);
        assertTrue(held.isEmpty(), "the group is already ours: no toggle per frame");

        CoopManualFireOverride.Step released = trigger.release();
        assertEquals(-1, released.groupToTurnOff());
        assertEquals(0, released.groupToTurnOn(), "the group was autofiring when the trigger took it: give it back");
        assertFalse(trigger.owns(0));
    }

    @Test
    void aGroupThatWasNotAutofiringIsLeftAlone() {
        CoopManualFireOverride trigger = new CoopManualFireOverride();

        assertTrue(trigger.tick(true, 1, false).isEmpty(), "a manual group needs no toggling");
        assertTrue(trigger.release().isEmpty(), "and nothing to restore");
    }

    @Test
    void switchingGroupsMidBurstGivesTheFirstOneBack() {
        CoopManualFireOverride trigger = new CoopManualFireOverride();

        trigger.tick(true, 0, true);
        CoopManualFireOverride.Step switched = trigger.tick(true, 1, true);

        assertEquals(1, switched.groupToTurnOff(), "the new group is freed...");
        assertEquals(0, switched.groupToTurnOn(), "...and the group the pilot left is not left disarmed");
        assertTrue(trigger.owns(1));
        assertFalse(trigger.owns(0));
    }

    @Test
    void aReleaseWithNoTriggerHeldIsFree() {
        CoopManualFireOverride trigger = new CoopManualFireOverride();
        assertTrue(trigger.tick(false, 0, true).isEmpty());
        assertTrue(trigger.release().isEmpty());
        assertTrue(trigger.tick(true, -1, false).isEmpty(), "a hull with no groups cannot be engaged");
        assertEquals(-1, trigger.group());
    }

    @Test
    void theTriggerFiresTheGroupTheClientSelected() {
        assertEquals(2, CoopRemotePilotShipAI.triggerGroupIndex(2, 3));
        assertEquals(0, CoopRemotePilotShipAI.triggerGroupIndex(-1, 3), "no selection means the first group");
        assertEquals(0, CoopRemotePilotShipAI.triggerGroupIndex(7, 3), "a stale index falls back to the first");
        assertEquals(-1, CoopRemotePilotShipAI.triggerGroupIndex(0, 0), "no groups, nothing to fire");
    }

    // ---- authority: the fire bit reaches a weapon ----------------------------------------------

    @Test
    void theTriggerFreesAnAutofiringGroupAndIssuesTheFireCommand() {
        RecordingShip ship = new RecordingShip();
        FakeGroup group0 = ship.addGroup(true);
        ship.addGroup(false);
        CoopRemotePilotShipAI ai = ai(ship);

        ai.applyInput(input(CoopCombatNetCodec.CMD_FIRE, 0));

        assertFalse(group0.autofiring, "an autofiring group ignores the trigger unless it is turned off first");
        assertEquals(1, group0.toggleOffCalls);
        assertTrue(ship.commands.contains(ShipCommand.FIRE), "the shot itself: " + ship.commands);
        assertEquals(0, ship.lastGroupIndex, "and it is aimed at the selected group");
        assertTrue(ship.commands.contains(ShipCommand.SELECT_GROUP),
                "Ship.fire() only advances the selected group, so one has to be selected: " + ship.commands);

        // Holding the trigger is level: no toggle storm, but a shot every frame.
        int fireCommandsBefore = ship.count(ShipCommand.FIRE);
        ai.applyInput(input(CoopCombatNetCodec.CMD_FIRE, 0));
        assertEquals(1, group0.toggleOffCalls, "holding the trigger must not toggle the group every frame");
        assertEquals(fireCommandsBefore + 1, ship.count(ShipCommand.FIRE));

        ai.applyInput(input(0, 0));
        assertTrue(group0.autofiring, "releasing the trigger gives the group its autofire back");
        assertEquals(1, group0.toggleOnCalls);
    }

    @Test
    void aTriggerOnAManualGroupLeavesAutofireAlone() {
        RecordingShip ship = new RecordingShip();
        FakeGroup group0 = ship.addGroup(false);
        CoopRemotePilotShipAI ai = ai(ship);

        ai.applyInput(input(CoopCombatNetCodec.CMD_FIRE, 0));
        ai.applyInput(input(0, 0));

        assertEquals(0, group0.toggleOffCalls);
        assertEquals(0, group0.toggleOnCalls);
        assertTrue(ship.commands.contains(ShipCommand.FIRE), "a manual group fires straight away");
    }

    // ---- fixtures --------------------------------------------------------------------------------

    private static CoopRemotePilotShipAI ai(RecordingShip ship) {
        return new CoopRemotePilotShipAI(ship.proxy, 7, new CoopLiveCombatSession(), () -> 0L);
    }

    private static PilotInput input(int mask, int selectedGroup) {
        return new PilotInput(BATTLE, 1, 7, mask, 500f, 250f, selectedGroup, 0);
    }

    /** A ship whose weapon groups are the only interesting part of it. */
    private static final class RecordingShip implements InvocationHandler {
        final List<ShipCommand> commands = new ArrayList<>();
        final List<WeaponGroupAPI> groups = new ArrayList<>();
        final Vector2f mouseTarget = new Vector2f(500f, 250f);
        final Vector2f location = new Vector2f(0f, 0f);
        final ShipAPI proxy;
        int lastGroupIndex = -1;

        RecordingShip() {
            this.proxy = (ShipAPI) Proxy.newProxyInstance(
                    CoopLiveControlsTest.class.getClassLoader(),
                    new Class<?>[]{ShipAPI.class}, this);
        }

        FakeGroup addGroup(boolean autofiring) {
            FakeGroup g = new FakeGroup(autofiring);
            groups.add(g.proxy);
            return g;
        }

        int count(ShipCommand command) {
            int n = 0;
            for (ShipCommand c : commands) {
                if (c == command) {
                    n++;
                }
            }
            return n;
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
            return switch (method.getName()) {
                case "giveCommand" -> {
                    commands.add((ShipCommand) args[0]);
                    if (args[0] == ShipCommand.FIRE || args[0] == ShipCommand.SELECT_GROUP) {
                        lastGroupIndex = (Integer) args[2];
                    }
                    yield null;
                }
                case "getWeaponGroupsCopy" -> List.copyOf(groups);
                case "getSelectedGroup" -> null;
                case "getSelectedGroupAPI" -> null;
                case "getMouseTarget" -> mouseTarget;
                case "getLocation" -> location;
                case "getFacing" -> 0f;
                case "getShield" -> null;
                case "getPhaseCloak" -> null;
                case "isAlive" -> true;
                case "isHulk" -> false;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                case "toString" -> "recordingShip";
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

        FakeGroup(boolean autofiring) {
            this.autofiring = autofiring;
            this.proxy = (WeaponGroupAPI) Proxy.newProxyInstance(
                    CoopLiveControlsTest.class.getClassLoader(),
                    new Class<?>[]{WeaponGroupAPI.class}, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
            switch (method.getName()) {
                case "isAutofiring":
                    return autofiring;
                case "toggleOn":
                    autofiring = true;
                    toggleOnCalls++;
                    return null;
                case "toggleOff":
                    autofiring = false;
                    toggleOffCalls++;
                    return null;
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                case "toString":
                    return "group(" + autofiring + ")";
                default:
                    return defaultValue(method.getReturnType());
            }
        }
    }

    /**
     * A projected fleet member: the two things instantiation asks about it, and nothing else.
     * {@code canBeDeployedForCombat()} reads crew (via getMinCrew) and the repair tracker's CR.
     */
    private static final class ProjectedMember {
        final FleetMemberAPI proxy;
        float crew;
        float cr = -1f;

        ProjectedMember(float minCrew) {
            this.proxy = (FleetMemberAPI) Proxy.newProxyInstance(
                    CoopLiveControlsTest.class.getClassLoader(),
                    new Class<?>[]{FleetMemberAPI.class},
                    (self, method, args) -> switch (method.getName()) {
                        case "getMinCrew" -> minCrew;
                        case "getCrewComposition" -> crewProxy();
                        case "getRepairTracker" -> repairTrackerProxy();
                        case "hashCode" -> System.identityHashCode(self);
                        case "equals" -> self == args[0];
                        case "toString" -> "projectedMember";
                        default -> defaultValue(method.getReturnType());
                    });
        }

        private CrewCompositionAPI crewProxy() {
            return (CrewCompositionAPI) Proxy.newProxyInstance(
                    CoopLiveControlsTest.class.getClassLoader(),
                    new Class<?>[]{CrewCompositionAPI.class},
                    (self, method, args) -> {
                        if ("setCrew".equals(method.getName())) {
                            crew = (Float) args[0];
                        }
                        if ("getCrew".equals(method.getName())) {
                            return crew;
                        }
                        return defaultValue(method.getReturnType());
                    });
        }

        private RepairTrackerAPI repairTrackerProxy() {
            return (RepairTrackerAPI) Proxy.newProxyInstance(
                    CoopLiveControlsTest.class.getClassLoader(),
                    new Class<?>[]{RepairTrackerAPI.class},
                    (self, method, args) -> {
                        if ("setCR".equals(method.getName())) {
                            cr = (Float) args[0];
                        }
                        if ("getCR".equals(method.getName())) {
                            return cr < 0f ? 0f : cr;
                        }
                        return defaultValue(method.getReturnType());
                    });
        }
    }

    @Test
    void theRecordingFixturesBehaveConsistently() {
        RecordingShip ship = new RecordingShip();
        FakeGroup g = ship.addGroup(true);
        assertTrue(g.proxy.isAutofiring());
        g.proxy.toggleOff();
        assertFalse(g.proxy.isAutofiring());
        assertNull(ship.proxy.getSelectedGroupAPI());
        assertEquals(g.proxy, ship.proxy.getWeaponGroupsCopy().get(0));
    }
}
