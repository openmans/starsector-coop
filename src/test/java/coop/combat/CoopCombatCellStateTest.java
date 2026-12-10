package coop.combat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P9: the combat cell body is the compact thing a late {@code COMBAT_INIT} needs - the battle, the
 * room it belongs to, who runs it, who is being seated, and whether that seat is a cockpit or a
 * camera. It is cached as opaque bytes, so this codec is the only place that knows the layout; a
 * body that cannot be decoded must read as a cache miss, never as an exception in a combat frame.
 */
class CoopCombatCellStateTest {

    private static final CoopCombatCellState STATE = new CoopCombatCellState(
            "session-a-17", "session-a", "host-player", "guest-player", true);

    @Test
    void everyFieldSurvivesTheByteBody() {
        byte[] body = STATE.encode();

        CoopCombatCellState decoded = CoopCombatCellState.decode(body);

        assertNotNull(decoded);
        assertEquals(STATE, decoded);
        assertEquals(STATE.hashCode(), decoded.hashCode());
        assertTrue(body.length < 256, "a cell body is a control frame, not a roster: " + body.length);
    }

    @Test
    void anObserverCameraRoundTripsAsSuch() {
        CoopCombatCellState observer = new CoopCombatCellState(
                "session-a-17", "session-a", "host-player", "watcher", false);

        CoopCombatCellState decoded = CoopCombatCellState.decode(observer.encode());

        assertNotNull(decoded);
        assertFalse(decoded.seat());
        assertEquals("watcher", decoded.guestMemberId());
    }

    @Test
    void blankFieldsAreEmptyNotNull() {
        CoopCombatCellState blank = new CoopCombatCellState(null, null, null, null, false);

        assertEquals("", blank.battleId());
        assertEquals("", blank.room());
        assertEquals("", blank.hostMemberId());
        assertEquals("", blank.guestMemberId());
        assertNotNull(CoopCombatCellState.decode(blank.encode()));
    }

    @Test
    void aCorruptOrForeignBodyIsAMissNotAThrow() {
        byte[] body = STATE.encode();
        assertNull(CoopCombatCellState.decode(null));
        assertNull(CoopCombatCellState.decode(new byte[0]));
        assertNull(CoopCombatCellState.decode(new byte[]{99, 1, 2, 3}), "unknown version");
        assertNull(CoopCombatCellState.decode(new byte[]{1}), "truncated header");
        byte[] truncated = new byte[body.length - 1];
        System.arraycopy(body, 0, truncated, 0, truncated.length);
        assertNull(CoopCombatCellState.decode(truncated), "half a field is not half a battle");
    }
}
