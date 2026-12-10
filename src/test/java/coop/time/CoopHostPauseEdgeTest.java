package coop.time;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live test 0.6.9: "esc не ставит игру на паузу". The pause key is normally captured by
 * {@code CoopHostPauseInputListener}; when that edge misses, vanilla pauses and the pump's own
 * setPaused(effectivePaused) wipes it the same frame. This rule is what tells a bare pause from a
 * screen pause - the one that must reach the partner and the one that must not.
 */
class CoopHostPauseEdgeTest {

    @Test
    void aBarePauseEdgeIsTheHostsOwnPress() {
        assertTrue(CoopHostPauseEdge.shouldPromote(true, false, false, false));
    }

    @Test
    void aScreenPauseIsNeverPromoted() {
        // A core tab, a dialog or a menu paused vanilla's clock; the partner must not freeze for it.
        assertFalse(CoopHostPauseEdge.shouldPromote(true, false, false, true));
    }

    @Test
    void combatIsNeverPromoted() {
        assertFalse(CoopHostPauseEdge.shouldPromote(true, false, true, false));
    }

    @Test
    void anEdgeWhileAlreadyHoldingIsNotASecondPress() {
        assertFalse(CoopHostPauseEdge.shouldPromote(true, true, false, false));
    }

    @Test
    void aRunningClockIsNotAnEdgeAtAll() {
        assertFalse(CoopHostPauseEdge.shouldPromote(false, false, false, false));
    }
}
