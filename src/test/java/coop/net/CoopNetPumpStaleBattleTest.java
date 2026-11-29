package coop.net;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The predicate behind {@code CoopNetPump.sanitizePlayerBattleAttachment}: only a battle that exists and
 * that the player is not on a side of may be detached.
 */
class CoopNetPumpStaleBattleTest {

    @Test
    void noBattleAtAllIsNotStale() {
        assertFalse(CoopNetPump.isStalePlayerBattle(true, false));
    }

    @Test
    void aBattleThePlayerIsInIsNotStale() {
        assertFalse(CoopNetPump.isStalePlayerBattle(false, true));
    }

    @Test
    void aBattleWithoutThePlayerIsStale() {
        assertTrue(CoopNetPump.isStalePlayerBattle(false, false));
    }
}
