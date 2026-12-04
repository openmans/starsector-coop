package coop.pvp;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R5: the end-of-battle condition, one row per way a duel can end.
 *
 * <p>The clock is handed in on every call, so the whole table runs without waiting. Two properties
 * matter beyond the rows themselves: the verdict latches (a late spawn frame cannot un-end a battle),
 * and a side that has not spawned yet is not a side that lost.
 */
class CoopPvpMatchTest {

    private static CoopPvpMatch match() {
        return new CoopPvpMatch(60_000L, 1_000L, 10_000L);
    }

    @Test
    void aNormalFightIsOngoingForBothSides() {
        CoopPvpMatch match = match();
        assertEquals(CoopPvpMatch.Outcome.ONGOING, match.observe(1, 1, 0L));
        assertEquals(CoopPvpMatch.Outcome.ONGOING, match.observe(1, 1, 5_000L));
        assertFalse(match.finished());
        assertEquals(CoopPvpMatch.Reason.NONE, match.reason());
    }

    @Test
    void noVerdictIsDeclaredBeforeTheMinimumWindow() {
        CoopPvpMatch match = match();
        assertEquals(CoopPvpMatch.Outcome.ONGOING, match.observe(0, 0, 0L));
        assertEquals(CoopPvpMatch.Outcome.ONGOING, match.observe(0, 1, 999L),
                "a battle that has just started has no ships on one side on purpose");
        assertEquals(CoopPvpMatch.Outcome.ONGOING, match.observe(0, 0, 1_000L),
                "the guest side was seen, but the host never had a hull - it is a broken setup, not a"
                        + " win, and the missing-side grace has not passed");
    }

    @Test
    void theSideWithAHullLeftWinsWhenTheOtherHasNone() {
        CoopPvpMatch match = match();
        match.observe(1, 1, 0L);
        assertEquals(CoopPvpMatch.Outcome.HOST_WIN, match.observe(1, 0, 2_000L));
        assertEquals(CoopPvpMatch.Reason.LAST_SHIP, match.reason());
        assertTrue(match.hasWinner());
        assertTrue(match.finished());
        assertEquals(2L, match.elapsedSeconds(2_000L));

        CoopPvpMatch other = match();
        other.observe(1, 1, 0L);
        assertEquals(CoopPvpMatch.Outcome.GUEST_WIN, other.observe(0, 1, 2_000L));
        assertEquals(CoopPvpMatch.Reason.LAST_SHIP, other.reason());
    }

    @Test
    void bothSidesEmptyAtOnceIsADraw() {
        CoopPvpMatch match = match();
        match.observe(1, 1, 0L);
        assertEquals(CoopPvpMatch.Outcome.DRAW, match.observe(0, 0, 2_000L));
        assertEquals(CoopPvpMatch.Reason.MUTUAL_ANNIHILATION, match.reason());
        assertFalse(match.hasWinner());
    }

    @Test
    void theTimeLimitIsADrawWhileBothSidesStillFly() {
        CoopPvpMatch match = new CoopPvpMatch(5_000L, 1_000L, 10_000L);
        match.observe(1, 1, 0L);
        assertEquals(CoopPvpMatch.Outcome.ONGOING, match.observe(1, 1, 4_999L));
        assertEquals(CoopPvpMatch.Outcome.DRAW, match.observe(1, 1, 5_000L));
        assertEquals(CoopPvpMatch.Reason.TIME_LIMIT, match.reason());
    }

    @Test
    void theTimeLimitDoesNotOutrankALastShip() {
        CoopPvpMatch match = new CoopPvpMatch(5_000L, 1_000L, 10_000L);
        match.observe(1, 1, 0L);
        assertEquals(CoopPvpMatch.Outcome.HOST_WIN, match.observe(1, 0, 5_000L),
                "the last ship is the outcome of the battle, not the clock that happened to expire"
                        + " on the same frame");
    }

    @Test
    void aSideThatNeverArrivedIsABrokenArenaNotAWin() {
        CoopPvpMatch missing = match();
        assertEquals(CoopPvpMatch.Outcome.ONGOING, missing.observe(1, 0, 0L));
        assertEquals(CoopPvpMatch.Outcome.ONGOING, missing.observe(1, 0, 9_999L));
        assertEquals(CoopPvpMatch.Outcome.DRAW, missing.observe(1, 0, 10_000L));
        assertEquals(CoopPvpMatch.Reason.MISSING_SIDE, missing.reason());

        CoopPvpMatch empty = match();
        assertEquals(CoopPvpMatch.Outcome.ONGOING, empty.observe(0, 0, 0L));
        assertEquals(CoopPvpMatch.Outcome.DRAW, empty.observe(0, 0, 10_000L));
        assertEquals(CoopPvpMatch.Reason.NO_SHIPS, empty.reason());
    }

    @Test
    void theVerdictLatchesForever() {
        CoopPvpMatch match = match();
        match.observe(1, 1, 0L);
        assertEquals(CoopPvpMatch.Outcome.HOST_WIN, match.observe(1, 0, 2_000L));
        // A late spawn frame cannot resurrect the duel.
        assertEquals(CoopPvpMatch.Outcome.HOST_WIN, match.observe(1, 1, 3_000L));
        assertEquals(CoopPvpMatch.Reason.LAST_SHIP, match.reason());
        assertEquals(2_000L, match.endedAtMillis());
    }

    @Test
    void elapsedUsesTheEndingMomentOnceItExists() {
        CoopPvpMatch match = match();
        match.observe(1, 1, 1_000L);
        match.observe(1, 0, 31_000L);
        assertEquals(30L, match.elapsedSeconds(99_999L),
                "the clock stops at the verdict, not at the moment somebody asks");
    }

    @Test
    void forSetupUsesTheArenasOwnTimeLimit() {
        CoopPvpSetup setup = new CoopPvpSetup("a", "host", "guest", "h", "w", 0, 1, 30L);
        CoopPvpMatch match = CoopPvpMatch.forSetup(setup);
        match.observe(1, 1, 0L);
        assertEquals(CoopPvpMatch.Outcome.ONGOING, match.observe(1, 1, 29_000L));
        assertEquals(CoopPvpMatch.Outcome.DRAW, match.observe(1, 1, 30_000L));
        assertEquals(CoopPvpMatch.Reason.TIME_LIMIT, match.reason());
    }
}
