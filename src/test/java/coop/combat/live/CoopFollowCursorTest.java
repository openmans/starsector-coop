package coop.combat.live;

import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import coop.combat.live.CoopCombatNetCodec.PilotInput;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.vector.Vector2f;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shift is Starsector's "follow the cursor", not a shield key. The client sends a level bit while
 * Shift is held, and the authority translates the world-space mouse point into turn/accelerate
 * commands; without the bit the old command path is untouched.
 */
class CoopFollowCursorTest {

    private static final int CMD = 0;

    @Test
    void cursorFollowTurnsTowardTheMouseAndAcceleratesWhenRoughlyAligned() {
        // 20° left of the bow: turn left and (|20| < 45) accelerate.
        assertEquals(CoopCombatNetCodec.CMD_TURN_LEFT | CoopCombatNetCodec.CMD_ACCEL,
                CoopRemotePilotShipAI.cursorFollowMask(0f, 0f, 0f, cos(20f), sin(20f)));

        // 20° right of the bow: the mirror image.
        assertEquals(CoopCombatNetCodec.CMD_TURN_RIGHT | CoopCombatNetCodec.CMD_ACCEL,
                CoopRemotePilotShipAI.cursorFollowMask(0f, 0f, 0f, cos(-20f), sin(-20f)));

        // 90° left: far off the bow, turn only - accelerating would fly past the target.
        assertEquals(CoopCombatNetCodec.CMD_TURN_LEFT,
                CoopRemotePilotShipAI.cursorFollowMask(0f, 0f, 0f, 0f, 100f));

        // 3°: inside the dead band, accelerate straight.
        assertEquals(CoopCombatNetCodec.CMD_ACCEL,
                CoopRemotePilotShipAI.cursorFollowMask(0f, 0f, 0f, cos(3f), sin(3f)));

        // A hull facing north and a target due east: 90° to the right.
        assertEquals(CoopCombatNetCodec.CMD_TURN_RIGHT,
                CoopRemotePilotShipAI.cursorFollowMask(90f, 0f, 0f, 100f, 0f));

        // Across the 0/360 seam: facing 350°, target 10° is 20° to the left.
        assertEquals(CoopCombatNetCodec.CMD_TURN_LEFT | CoopCombatNetCodec.CMD_ACCEL,
                CoopRemotePilotShipAI.cursorFollowMask(350f, 0f, 0f, cos(10f), sin(10f)));
    }

    @Test
    void theAngleDeltaIsNormalisedToTheShortWayRound() {
        assertEquals(20f, CoopRemotePilotShipAI.normalizeAngleDelta(380f), 0.001f);
        assertEquals(-20f, CoopRemotePilotShipAI.normalizeAngleDelta(-380f), 0.001f);
        assertEquals(-180f, CoopRemotePilotShipAI.normalizeAngleDelta(180f), 0.001f);
    }

    @Test
    void anInputWithoutTheFollowBitKeepsTheOldCommandPath() {
        RecordingShip bare = new RecordingShip(0f);
        CoopRemotePilotShipAI ai = new CoopRemotePilotShipAI(bare.proxy, 7,
                new CoopLiveCombatSession(), () -> 0L);

        ai.applyInput(input(CMD, 0f, 100f));

        assertTrue(bare.commands.isEmpty(),
                "mask 0 must issue no turn of its own: " + bare.commands);
    }

    @Test
    void theFollowBitTurnsTheHullTowardTheMouseTarget() {
        RecordingShip ship = new RecordingShip(0f);
        CoopRemotePilotShipAI ai = new CoopRemotePilotShipAI(ship.proxy, 7,
                new CoopLiveCombatSession(), () -> 0L);

        ai.applyInput(input(CoopCombatNetCodec.CMD_FOLLOW_CURSOR, 0f, 100f));

        assertEquals(List.of(ShipCommand.TURN_LEFT), ship.commands,
                "90° off the bow is a turn, not a burn");
        assertEquals(0f, ship.mouseTarget.x, 0.001f);
        assertEquals(100f, ship.mouseTarget.y, 0.001f,
                "the same world-space point is left for turret tracking");
    }

    // ---- fixtures ---------------------------------------------------------------------------------

    private static PilotInput input(int mask, float mouseX, float mouseY) {
        return new PilotInput("battle-follow", 1, 7, mask, mouseX, mouseY, 0, 0);
    }

    private static float cos(float deg) {
        return (float) Math.cos(Math.toRadians(deg));
    }

    private static float sin(float deg) {
        return (float) Math.sin(Math.toRadians(deg));
    }

    private static final class RecordingShip implements InvocationHandler {
        final List<ShipCommand> commands = new ArrayList<>();
        final Vector2f mouseTarget = new Vector2f();
        final Vector2f location = new Vector2f(0f, 0f);
        final ShipAPI proxy;
        float facing;

        RecordingShip(float facing) {
            this.facing = facing;
            this.proxy = (ShipAPI) Proxy.newProxyInstance(
                    CoopFollowCursorTest.class.getClassLoader(),
                    new Class<?>[]{ShipAPI.class}, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
            return switch (method.getName()) {
                case "giveCommand" -> {
                    commands.add((ShipCommand) args[0]);
                    yield null;
                }
                case "getMouseTarget" -> mouseTarget;
                case "getLocation" -> location;
                case "getFacing" -> facing;
                case "getShield" -> null;
                case "getPhaseCloak" -> null;
                case "getWeaponGroupsCopy" -> List.of();
                case "isAlive" -> true;
                case "isHulk" -> false;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                case "toString" -> "recordingShip";
                default -> defaultValue(method.getReturnType());
            };
        }
    }
}
