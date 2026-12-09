package coop.combat.live;

import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import coop.combat.live.CoopCombatNetCodec.PilotInput;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Who fires, and how many times per frame.
 *
 * <p>The 0.5.2 report was "оружие стреляет очень быстро": the client set {@code CMD_FIRE} and
 * {@code CMD_USE_SELECTED} on the same frame, the authority issued both, and vanilla runs BOTH
 * through {@code Ship.fire(boolean, Vector2f, float)} — whose whole body is
 * {@code selected.advance(fire, target, amount)}. Two calls per frame with the same dt means every
 * weapon's cooldown falls twice as fast, i.e. ~2x the vanilla rate. These tests pin "one trigger,
 * one command", and the target write that goes with the same input frame.
 */
class CoopPilotFireCommandTest {

    private static final String BATTLE = "battle-1";
    private static final int SEAT = 7;

    @Test
    void theTwoFireBitsAreAliasesOfTheSameShot() {
        assertFalse(CoopPilotCockpit.firesThisFrame(false, false), "no trigger, no shot");
        assertTrue(CoopPilotCockpit.firesThisFrame(true, false), "the live client's bit");
        assertTrue(CoopPilotCockpit.firesThisFrame(false, true), "an older client's bit alone still fires");
        assertTrue(CoopPilotCockpit.firesThisFrame(true, true), "both bits are still one trigger");
    }

    @Test
    void aMaskWithBothFireBitsIssuesExactlyOneFireCommand() {
        RecordingShip ship = new RecordingShip();
        ship.addGroup(false); // already manual: no autofire toggle to confuse the count
        CoopRemotePilotShipAI ai = ai(ship);

        ai.applyInput(input(CoopCombatNetCodec.CMD_FIRE | CoopCombatNetCodec.CMD_USE_SELECTED));

        assertEquals(1, ship.count(ShipCommand.FIRE),
                "two firing commands per frame ran the weapon group twice: " + ship.commands);
        assertEquals(0, ship.count(ShipCommand.USE_SELECTED_GROUP),
                "and the alias is not a second command: " + ship.commands);
    }

    @Test
    void anOlderClientSBothBitsAreCollapsedNotTrusted() {
        RecordingShip ship = new RecordingShip();
        ship.addGroup(false);
        CoopRemotePilotShipAI ai = ai(ship);

        for (int frame = 0; frame < 5; frame++) {
            ai.applyInput(input(CoopCombatNetCodec.CMD_FIRE | CoopCombatNetCodec.CMD_USE_SELECTED));
        }

        assertEquals(5, ship.count(ShipCommand.FIRE), "one shot command per frame, not two: " + ship.commands);
    }

    @Test
    void noTriggerIssuesNoFireCommand() {
        RecordingShip ship = new RecordingShip();
        ship.addGroup(false);
        CoopRemotePilotShipAI ai = ai(ship);

        ai.applyInput(input(CoopCombatNetCodec.CMD_ACCEL));

        assertEquals(0, ship.count(ShipCommand.FIRE));
        assertTrue(ship.commands.contains(ShipCommand.ACCELERATE));
    }

    // ---- the target the same packet carries ------------------------------------------------------

    @Test
    void thePilotSTargetIsWrittenOnTheHullTheAuthorityFlies() {
        RecordingShip ship = new RecordingShip();
        ship.addGroup(false);
        RecordingShip enemy = new RecordingShip();
        CoopRemotePilotShipAI ai = ai(ship);
        ai.setShipLookup(netId -> netId == 5 ? enemy.proxy : null);

        ai.applyInput(inputWithTarget(0, 5));

        assertSame(enemy.proxy, ship.target, "the hull now aims at what the pilot selected");
    }

    @Test
    void anIdTheAuthorityDoesNotKnowYetKeepsTheOldTargetAndIsRetried() {
        RecordingShip ship = new RecordingShip();
        ship.addGroup(false);
        RecordingShip first = new RecordingShip();
        RecordingShip later = new RecordingShip();
        CoopRemotePilotShipAI ai = ai(ship);

        ai.setShipLookup(netId -> netId == 5 ? first.proxy : null);
        ai.applyInput(inputWithTarget(0, 5));
        assertSame(first.proxy, ship.target);

        // The new selection names a hull whose spawn frame has not arrived yet: the pilot's choice is
        // not wrong, so the hull keeps what it has instead of being cleared for a frame.
        ai.setShipLookup(netId -> null);
        ai.applyInput(inputWithTarget(0, 9));
        assertSame(first.proxy, ship.target, "an unknown net id is a race, not a clear");

        ai.setShipLookup(netId -> netId == 9 ? later.proxy : null);
        ai.applyInput(inputWithTarget(0, 9));
        assertSame(later.proxy, ship.target, "and it is retried until it resolves");
    }

    @Test
    void aTargetThatDiedIsCleared() {
        RecordingShip ship = new RecordingShip();
        ship.addGroup(false);
        RecordingShip enemy = new RecordingShip();
        CoopRemotePilotShipAI ai = ai(ship);

        ai.setShipLookup(netId -> netId == 5 ? enemy.proxy : null);
        ai.applyInput(inputWithTarget(0, 5));
        assertSame(enemy.proxy, ship.target);

        enemy.dead = true; // the hull is still in the engine, but a wreck
        ai.applyInput(inputWithTarget(0, 5));

        assertNull(ship.target, "a dead target must not stay selected");
    }

    @Test
    void anEmptySelectionClearsTheTarget() {
        RecordingShip ship = new RecordingShip();
        ship.addGroup(false);
        RecordingShip enemy = new RecordingShip();
        CoopRemotePilotShipAI ai = ai(ship);
        ai.setShipLookup(netId -> enemy.proxy);

        ai.applyInput(inputWithTarget(0, 5));
        ai.applyInput(inputWithTarget(0, 0));

        assertNull(ship.target, "the pilot's clear reaches the hull");
    }

    @Test
    void aPeerWithoutATargetFieldNeverTouchesTheTarget() {
        RecordingShip ship = new RecordingShip();
        ship.addGroup(false);
        RecordingShip enemy = new RecordingShip();
        CoopRemotePilotShipAI ai = ai(ship);
        ai.setShipLookup(netId -> enemy.proxy);

        ai.applyInput(input(CoopCombatNetCodec.CMD_ACCEL));

        assertNull(ship.target, "nothing to set, nothing to clear");
        assertEquals(0, ship.setTargetCalls);
    }

    @Test
    void aTargetTheHullsAIOverwroteIsPutBackOnAThrottle() {
        RecordingShip ship = new RecordingShip();
        ship.addGroup(false);
        RecordingShip enemy = new RecordingShip();
        RecordingShip somethingElse = new RecordingShip();
        long[] now = {1_000L};
        CoopRemotePilotShipAI ai = new CoopRemotePilotShipAI(
                ship.proxy, SEAT, new CoopLiveCombatSession(), () -> now[0]);
        ai.setShipLookup(netId -> netId == 5 ? enemy.proxy : null);

        ai.applyInput(inputWithTarget(0, 5));
        assertSame(enemy.proxy, ship.target);

        // Vanilla's own weapon AI left a different target on the hull: the pilot's choice goes back,
        // at most twice a second rather than every frame.
        ship.target = somethingElse.proxy;
        now[0] += 100L;
        ai.applyInput(inputWithTarget(0, 5));
        assertSame(somethingElse.proxy, ship.target, "a re-assert is throttled, not per frame");

        now[0] += CoopRemotePilotShipAI.TARGET_REASSERT_MILLIS;
        ai.applyInput(inputWithTarget(0, 5));
        assertSame(enemy.proxy, ship.target, "and it does happen");
    }

    @Test
    void aHullThatAlreadyHoldsTheTargetIsNotRewrittenEveryFrame() {
        RecordingShip ship = new RecordingShip();
        ship.addGroup(false);
        RecordingShip enemy = new RecordingShip();
        CoopRemotePilotShipAI ai = ai(ship);
        ai.setShipLookup(netId -> enemy.proxy);

        ai.applyInput(inputWithTarget(0, 5));
        int afterFirst = ship.setTargetCalls;
        ai.applyInput(inputWithTarget(0, 5));

        assertEquals(afterFirst, ship.setTargetCalls, "level state: one write, then quiet");
    }

    // ---- fixtures --------------------------------------------------------------------------------

    private static CoopRemotePilotShipAI ai(RecordingShip ship) {
        return new CoopRemotePilotShipAI(ship.proxy, SEAT, new CoopLiveCombatSession(), () -> 1_000L);
    }

    private static PilotInput input(int mask) {
        return new PilotInput(BATTLE, 1, SEAT, mask, 500f, 250f, 0, 0);
    }

    private static PilotInput inputWithTarget(int mask, int targetNetId) {
        return new PilotInput(BATTLE, 1, SEAT, mask, 500f, 250f, 0, 0, targetNetId);
    }

    /** A hull whose weapon groups, commands and target are the only interesting parts of it. */
    private static final class RecordingShip implements InvocationHandler {
        final List<ShipCommand> commands = new ArrayList<>();
        final List<WeaponGroupAPI> groups = new ArrayList<>();
        final org.lwjgl.util.vector.Vector2f mouseTarget = new org.lwjgl.util.vector.Vector2f(500f, 250f);
        final ShipAPI proxy;
        ShipAPI target;
        int setTargetCalls;
        boolean dead;

        RecordingShip() {
            this.proxy = (ShipAPI) java.lang.reflect.Proxy.newProxyInstance(
                    CoopPilotFireCommandTest.class.getClassLoader(),
                    new Class<?>[]{ShipAPI.class}, this);
        }

        void addGroup(boolean autofiring) {
            groups.add(new FakeGroup(autofiring).proxy);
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
        public Object invoke(Object self, java.lang.reflect.Method method, Object[] args) {
            switch (method.getName()) {
                case "giveCommand":
                    commands.add((ShipCommand) args[0]);
                    return null;
                case "getShipTarget":
                    return target;
                case "setShipTarget":
                    target = (ShipAPI) args[0];
                    setTargetCalls++;
                    return null;
                case "getWeaponGroupsCopy":
                    return List.copyOf(groups);
                case "getSelectedGroup":
                    return null;
                case "getSelectedGroupAPI":
                    return null;
                case "getMouseTarget":
                    return mouseTarget;
                case "getShield":
                    return null;
                case "getPhaseCloak":
                    return null;
                case "isAlive":
                    return !dead;
                case "isHulk":
                    return dead;
                case "hashCode":
                    return System.identityHashCode(self);
                case "equals":
                    return self == args[0];
                case "toString":
                    return "recordingShip";
                default:
                    return defaultValue(method.getReturnType());
            }
        }
    }

    private static final class FakeGroup {
        final WeaponGroupAPI proxy;
        final boolean[] autofiring;

        FakeGroup(boolean autofiring) {
            this.autofiring = new boolean[]{autofiring};
            this.proxy = (WeaponGroupAPI) java.lang.reflect.Proxy.newProxyInstance(
                    CoopPilotFireCommandTest.class.getClassLoader(),
                    new Class<?>[]{WeaponGroupAPI.class},
                    (self, method, args) -> {
                        switch (method.getName()) {
                            case "isAutofiring":
                                return this.autofiring[0];
                            case "toggleOn":
                                this.autofiring[0] = true;
                                return null;
                            case "toggleOff":
                                this.autofiring[0] = false;
                                return null;
                            case "hashCode":
                                return System.identityHashCode(self);
                            case "equals":
                                return self == args[0];
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });
        }
    }

    /** What a JDK proxy has to return for a primitive, so an unhandled getter reads as "nothing". */
    static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == char.class) {
            return (char) 0;
        }
        return null;
    }
}
