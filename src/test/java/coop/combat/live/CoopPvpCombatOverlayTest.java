package coop.combat.live;

import com.fs.starfarer.api.input.InputEventAPI;
import coop.pvp.CoopPvpResult;
import org.junit.jupiter.api.Test;
import org.lwjgl.input.Keyboard;

import java.lang.reflect.Proxy;
import java.util.List;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R5: the result screen's latch. Once a player has dismissed a verdict (or the auto-exit fired), it
 * must never come back on the next combat frame - the result itself outlives the overlay on the
 * session, so a naive "show whenever there is a result" would re-open the screen the player just
 * closed.
 */
class CoopPvpCombatOverlayTest {

    private static final CoopPvpResult RESULT = new CoopPvpResult(0, "last_ship", 42L);

    @Test
    void theVerdictIsShownOnceAndStaysUntilTheMinimumTime() {
        CoopPvpCombatOverlay overlay = new CoopPvpCombatOverlay();
        overlay.show(RESULT, 0, 1_000L);
        assertTrue(overlay.isVisible());
        assertFalse(overlay.consumeAcknowledged(1_000L));

        CoopPvpCombatOverlay second = new CoopPvpCombatOverlay();
        second.show(RESULT, 0, 1_000L);
        second.show(RESULT, 1, 2_000L);
        assertFalse(second.noteInput(List.of(enter()), 1_100L),
                "a click this soon after the verdict is a shot already in flight");
        assertFalse(second.consumeAcknowledged(1_100L));
    }

    @Test
    void enterDismissesAndTheVerdictNeverComesBack() {
        CoopPvpCombatOverlay overlay = new CoopPvpCombatOverlay();
        overlay.show(RESULT, 0, 0L);
        assertTrue(overlay.noteInput(List.of(enter()), CoopPvpCombatOverlay.MIN_VISIBLE_MILLIS + 1L));
        assertTrue(overlay.consumeAcknowledged(CoopPvpCombatOverlay.MIN_VISIBLE_MILLIS + 2L));

        overlay.reset();
        assertFalse(overlay.isVisible());
        overlay.show(RESULT, 0, 10_000L);
        assertFalse(overlay.isVisible(),
                "the same verdict must not re-open the screen the player dismissed");
    }

    @Test
    void aNewArenaGetsAFreshResultScreen() {
        CoopPvpCombatOverlay overlay = new CoopPvpCombatOverlay();
        overlay.show(RESULT, 0, 0L);
        overlay.noteInput(List.of(enter()), 5_000L);
        assertTrue(overlay.consumeAcknowledged(5_001L));
        overlay.reset();

        overlay.prepareForBattle();
        overlay.show(new CoopPvpResult(-1, "time_limit", 300L), 0, 20_000L);
        assertTrue(overlay.isVisible(), "the next duel's verdict is not the old one");
    }

    @Test
    void theOverlayLeavesOnItsOwnIfNobodyDismissesIt() {
        CoopPvpCombatOverlay overlay = new CoopPvpCombatOverlay();
        overlay.show(RESULT, 0, 0L);
        assertFalse(overlay.consumeAcknowledged(CoopPvpCombatOverlay.AUTO_EXIT_MILLIS - 1L));
        assertTrue(overlay.consumeAcknowledged(CoopPvpCombatOverlay.AUTO_EXIT_MILLIS),
                "a player who walked away must not strand the other side in a finished battle");
    }

    @Test
    void aClickAlsoDismisses() {
        CoopPvpCombatOverlay overlay = new CoopPvpCombatOverlay();
        overlay.show(RESULT, 0, 0L);
        assertTrue(overlay.noteInput(List.of(click()), CoopPvpCombatOverlay.MIN_VISIBLE_MILLIS + 1L));
        assertTrue(overlay.consumeAcknowledged(CoopPvpCombatOverlay.MIN_VISIBLE_MILLIS + 2L));
    }

    @Test
    void aConsumedEventIsNotAnAcknowledgement() {
        CoopPvpCombatOverlay overlay = new CoopPvpCombatOverlay();
        overlay.show(RESULT, 0, 0L);
        InputEventAPI consumed = enter();
        consumed.consume();
        assertFalse(overlay.noteInput(List.of(consumed),
                CoopPvpCombatOverlay.MIN_VISIBLE_MILLIS + 1L));
        assertFalse(overlay.consumeAcknowledged(CoopPvpCombatOverlay.MIN_VISIBLE_MILLIS + 2L));
    }

    // ---- fake input ----------------------------------------------------------------------------

    private static InputEventAPI enter() {
        return event(true, false);
    }

    private static InputEventAPI click() {
        return event(false, true);
    }

    /** One keyboard/click event whose {@code consume()} actually sticks, like the engine's. */
    private static InputEventAPI event(boolean key, boolean lmb) {
        java.util.concurrent.atomic.AtomicBoolean consumed =
                new java.util.concurrent.atomic.AtomicBoolean();
        return (InputEventAPI) Proxy.newProxyInstance(
                CoopPvpCombatOverlayTest.class.getClassLoader(),
                new Class<?>[]{InputEventAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isKeyDownEvent" -> key;
                    case "isLMBDownEvent" -> lmb;
                    case "getEventValue" -> Keyboard.KEY_RETURN;
                    case "isConsumed" -> consumed.get();
                    case "consume" -> {
                        consumed.set(true);
                        yield null;
                    }
                    case "logEvent" -> null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }
}
