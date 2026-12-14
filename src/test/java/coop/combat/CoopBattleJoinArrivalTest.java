package coop.combat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The arrival table for a wire-announced partner battle: when the player jumps into the fight's
 * system the banner must become joinable (or name the real distance); elsewhere it stays the
 * "another part of the map" notice.
 */
class CoopBattleJoinArrivalTest {

    private static final int RANGE = 3000;

    @Test
    void inTheBattleSystemWithTheMirrorInRangeIsJoinable() {
        CoopBattleJoinArrival.Decision d =
                CoopBattleJoinArrival.decide("Corvus", "Corvus", true, 800f, RANGE);

        assertEquals(CoopBattleJoinArrival.Relation.IN_RANGE, d.relation());
        assertTrue(d.sameSystem());
        assertTrue(d.distanceKnown());
        assertTrue(d.joinable());
        assertEquals(800f, d.distanceSu());
    }

    @Test
    void inTheBattleSystemButTooFarKeepsTheRealDistance() {
        CoopBattleJoinArrival.Decision d =
                CoopBattleJoinArrival.decide("Corvus", "Corvus", true, 20_000f, RANGE);

        assertEquals(CoopBattleJoinArrival.Relation.TOO_FAR, d.relation());
        assertTrue(d.sameSystem());
        assertTrue(d.distanceKnown());
        assertFalse(d.joinable());
        assertEquals(20_000f, d.distanceSu());
    }

    @Test
    void inTheBattleSystemWithNoReadableMirrorIsStillJoinable() {
        CoopBattleJoinArrival.Decision d =
                CoopBattleJoinArrival.decide("Corvus", "Corvus", false, Float.NaN, RANGE);

        assertEquals(CoopBattleJoinArrival.Relation.IN_RANGE, d.relation());
        assertTrue(d.sameSystem());
        assertFalse(d.distanceKnown());
        assertTrue(d.joinable());
    }

    @Test
    void anotherSystemIsElsewhereWhateverTheMirrorSays() {
        CoopBattleJoinArrival.Decision d =
                CoopBattleJoinArrival.decide("Al Gebbar", "Corvus", true, 800f, RANGE);

        assertEquals(CoopBattleJoinArrival.Relation.ELSEWHERE, d.relation());
        assertFalse(d.sameSystem());
        assertFalse(d.distanceKnown());
        assertFalse(d.joinable());
        assertTrue(Float.isNaN(d.distanceSu()));
    }

    @Test
    void systemNamesAreComparedTrimmedAndCaseInsensitive() {
        CoopBattleJoinArrival.Decision d =
                CoopBattleJoinArrival.decide(" corvus ", " Corvus ", true, 100f, RANGE);

        assertEquals(CoopBattleJoinArrival.Relation.IN_RANGE, d.relation());
    }

    @Test
    void blankBattlePlaceFallsBackToTheMirrorBeingHere() {
        CoopBattleJoinArrival.Decision here =
                CoopBattleJoinArrival.decide("", "Corvus", true, 100f, RANGE);
        CoopBattleJoinArrival.Decision absent =
                CoopBattleJoinArrival.decide("", "Corvus", false, Float.NaN, RANGE);

        assertTrue(here.joinable());
        assertFalse(absent.joinable());
        assertEquals(CoopBattleJoinArrival.Relation.ELSEWHERE, absent.relation());
    }

    @Test
    void blankLocalLocationIsNeverTheBattleSystem() {
        CoopBattleJoinArrival.Decision d =
                CoopBattleJoinArrival.decide("Corvus", "", true, 100f, RANGE);

        assertEquals(CoopBattleJoinArrival.Relation.ELSEWHERE, d.relation());
    }

    @Test
    void legacyDistanceFormPreservesTheUnknownDistanceMeaning() {
        assertEquals(CoopBattleJoinArrival.Relation.ELSEWHERE,
                CoopBattleJoinArrival.fromDistance(Float.NaN, RANGE).relation());
        assertEquals(CoopBattleJoinArrival.Relation.IN_RANGE,
                CoopBattleJoinArrival.fromDistance(800f, RANGE).relation());
        assertEquals(CoopBattleJoinArrival.Relation.TOO_FAR,
                CoopBattleJoinArrival.fromDistance(20_000f, RANGE).relation());
        assertFalse(CoopBattleJoinArrival.fromDistance(-1f, RANGE).joinable());
    }
}
