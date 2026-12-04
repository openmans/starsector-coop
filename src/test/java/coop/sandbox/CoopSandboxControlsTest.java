package coop.sandbox;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11.2: the scene controls' pure rules - time, spawn points, hull maths and guest rights. */
class CoopSandboxControlsTest {

    @Test
    void theTimeMultiplierCyclesThroughTheThreeOfferedSpeeds() {
        assertEquals(CoopSandboxControls.TIME_HALF,
                CoopSandboxControls.nextTimeMult(CoopSandboxControls.TIME_FULL));
        assertEquals(CoopSandboxControls.TIME_QUARTER,
                CoopSandboxControls.nextTimeMult(CoopSandboxControls.TIME_HALF));
        assertEquals(CoopSandboxControls.TIME_FULL,
                CoopSandboxControls.nextTimeMult(CoopSandboxControls.TIME_QUARTER));
        assertEquals(CoopSandboxControls.TIME_FULL, CoopSandboxControls.nextTimeMult(0.75f));
    }

    @Test
    void anUnknownTimeMultiplierSnapsToTheNearestOfferedSpeed() {
        assertEquals(CoopSandboxControls.TIME_HALF, CoopSandboxControls.sanitiseTimeMult(0.6f));
        assertEquals(CoopSandboxControls.TIME_QUARTER, CoopSandboxControls.sanitiseTimeMult(0.3f));
        assertEquals(CoopSandboxControls.TIME_FULL, CoopSandboxControls.sanitiseTimeMult(7f));
        assertEquals(CoopSandboxControls.TIME_FULL, CoopSandboxControls.sanitiseTimeMult(Float.NaN));
        assertEquals("0.5x", CoopSandboxControls.timeLabel(0.5f));
        assertEquals("0.25x", CoopSandboxControls.timeLabel(0.25f));
        assertEquals("1x", CoopSandboxControls.timeLabel(1f));
        assertFalse(CoopSandboxControls.isOfferedTimeMult(0.75f));
        assertTrue(CoopSandboxControls.isOfferedTimeMult(0.25f));
    }

    @Test
    void theSpawnPointCyclesInPanelOrderAndRoundTripsByWireId() {
        assertEquals(CoopSandboxControls.SpawnPoint.OWN_SHIP,
                CoopSandboxControls.SpawnPoint.CURSOR.next());
        assertEquals(CoopSandboxControls.SpawnPoint.LINE,
                CoopSandboxControls.SpawnPoint.OWN_SHIP.next());
        assertEquals(CoopSandboxControls.SpawnPoint.CURSOR,
                CoopSandboxControls.SpawnPoint.LINE.next());
        for (CoopSandboxControls.SpawnPoint point : CoopSandboxControls.SpawnPoint.values()) {
            assertEquals(point, CoopSandboxControls.SpawnPoint.byId(point.id()));
            assertEquals(point, CoopSandboxControls.SpawnPoint.byOrdinal(point.ordinal()));
            assertFalse(point.label().isEmpty());
        }
        assertEquals(CoopSandboxControls.SpawnPoint.OWN_SHIP,
                CoopSandboxControls.SpawnPoint.byId("nonsense"));
    }

    @Test
    void aCursorSpawnLandsExactlyAtTheCursor() {
        CoopSandboxControls.Spot spot = CoopSandboxControls.spot(
                CoopSandboxControls.SpawnPoint.CURSOR, 1200f, -340f, 10f, 20f, 45f,
                CoopSandboxShip.TEAM_PLAYER, 7);
        assertEquals(1200f, spot.x());
        assertEquals(-340f, spot.y());
        assertEquals(45f, spot.facing());
        assertEquals("1200, -340", spot.describe());
    }

    @Test
    void anOwnShipSpawnFansOutAroundThePilotAndNeverStacks() {
        CoopSandboxControls.Spot first = CoopSandboxControls.spot(
                CoopSandboxControls.SpawnPoint.OWN_SHIP, 0f, 0f, 100f, 200f, 90f,
                CoopSandboxShip.TEAM_PLAYER, 0);
        CoopSandboxControls.Spot second = CoopSandboxControls.spot(
                CoopSandboxControls.SpawnPoint.OWN_SHIP, 0f, 0f, 100f, 200f, 90f,
                CoopSandboxShip.TEAM_PLAYER, 1);
        assertEquals(90f, first.facing());
        assertFalse(first.x() == second.x() && first.y() == second.y());
        double distance = Math.hypot(first.x() - 100f, first.y() - 200f);
        assertEquals(CoopSandboxControls.FAN_RADIUS, (float) distance, 0.5f);
    }

    @Test
    void theBattleLinePutsAlliesSouthAndEnemiesNorth() {
        CoopSandboxControls.Spot ally = CoopSandboxControls.spot(
                CoopSandboxControls.SpawnPoint.LINE, 0f, 0f, 0f, 0f, 0f,
                CoopSandboxShip.TEAM_PLAYER, 0);
        CoopSandboxControls.Spot enemy = CoopSandboxControls.spot(
                CoopSandboxControls.SpawnPoint.LINE, 0f, 0f, 0f, 0f, 0f,
                CoopSandboxShip.TEAM_ENEMY, 0);
        CoopSandboxControls.Spot neutral = CoopSandboxControls.spot(
                CoopSandboxControls.SpawnPoint.LINE, 0f, 0f, 0f, 0f, 0f,
                CoopSandboxShip.TEAM_NEUTRAL, 0);
        assertTrue(ally.y() < 0f);
        assertTrue(enemy.y() > 0f);
        assertEquals(CoopSandboxControls.LINE_DISTANCE * 0.5f, neutral.y(), 0.001f);
        assertEquals(90f, ally.facing());
        assertEquals(270f, enemy.facing());
        // The line is five hulls wide: index 5 starts a second row, not a sixth column.
        CoopSandboxControls.Spot sixth = CoopSandboxControls.spot(
                CoopSandboxControls.SpawnPoint.LINE, 0f, 0f, 0f, 0f, 0f,
                CoopSandboxShip.TEAM_ENEMY, 5);
        assertTrue(sixth.y() > enemy.y());
        assertEquals(-2f * CoopSandboxControls.FAN_RADIUS, sixth.x());
    }

    @Test
    void fractionsClampStepAndPrintAsPercent() {
        assertEquals(1f, CoopSandboxControls.clamp01(4f));
        assertEquals(0f, CoopSandboxControls.clamp01(-1f));
        assertEquals(0f, CoopSandboxControls.clamp01(Float.NaN));
        assertEquals(0.5f, CoopSandboxControls.stepFraction(0.4f, 1));
        assertEquals(0.3f, CoopSandboxControls.stepFraction(0.4f, -1));
        assertEquals(1f, CoopSandboxControls.stepFraction(0.95f, 1));
        assertEquals(0f, CoopSandboxControls.stepFraction(0.05f, -1));
        assertEquals("40%", CoopSandboxControls.percent(0.4f));
        assertEquals("100%", CoopSandboxControls.percent(3f));
    }

    @Test
    void aQuarterTurnWrapsInsideTheCircle() {
        assertEquals(90f, CoopSandboxControls.facingAfterTurns(0f, 1));
        assertEquals(180f, CoopSandboxControls.facingAfterTurns(0f, 2));
        assertEquals(0f, CoopSandboxControls.facingAfterTurns(270f, 1));
        assertEquals(350f, CoopSandboxControls.facingAfterTurns(-10f, 0));
        assertEquals(350f, CoopSandboxControls.facingAfterTurns(710f, 0));
    }

    @Test
    void focusStepsWrapAndAnEmptyRosterHasNoFocus() {
        assertEquals(0, CoopSandboxControls.nextFocusIndex(-1, 3, 1));
        assertEquals(1, CoopSandboxControls.nextFocusIndex(0, 3, 1));
        assertEquals(0, CoopSandboxControls.nextFocusIndex(2, 3, 1));
        assertEquals(2, CoopSandboxControls.nextFocusIndex(0, 3, -1));
        assertEquals(-1, CoopSandboxControls.nextFocusIndex(0, 0, 1));
        assertEquals(0, CoopSandboxControls.nextFocusIndex(9, 2, 1));
    }

    @Test
    void aGuestMayRemoveItsOwnHullButNeverSomebodyElses() {
        assertTrue(CoopSandboxControls.mayRemoveHull("host", "guest", false, true));
        assertTrue(CoopSandboxControls.mayRemoveHull("guest", "guest", false, false));
        assertTrue(CoopSandboxControls.mayRemoveHull("guest", "", false, false));
        assertFalse(CoopSandboxControls.mayRemoveHull("guest", "host", false, false));
        // A seated hull is refused for everybody, the host included.
        assertFalse(CoopSandboxControls.mayRemoveHull("host", "host", true, true));
        assertFalse(CoopSandboxControls.mayRemoveHull("guest", "guest", true, false));
        assertFalse(CoopSandboxControls.mayRemoveHull("", "guest", false, false));
    }

    @Test
    void teamLabelsCoverTheThreeSupportedSides() {
        assertEquals("ally", CoopSandboxControls.teamLabel(CoopSandboxShip.TEAM_PLAYER));
        assertEquals("enemy", CoopSandboxControls.teamLabel(CoopSandboxShip.TEAM_ENEMY));
        assertEquals("neutral", CoopSandboxControls.teamLabel(CoopSandboxShip.TEAM_NEUTRAL));
        assertEquals(CoopSandboxShip.TEAM_NEUTRAL, CoopSandboxControls.normaliseTeam(2));
        assertEquals(CoopSandboxShip.TEAM_PLAYER, CoopSandboxControls.normaliseTeam(9));
        assertTrue(CoopSandboxControls.isSeatableTeam(CoopSandboxShip.TEAM_PLAYER));
        assertFalse(CoopSandboxControls.isSeatableTeam(CoopSandboxShip.TEAM_ENEMY));
        assertFalse(CoopSandboxControls.isSeatableTeam(CoopSandboxShip.TEAM_NEUTRAL));
        assertNotNull(CoopSandboxControls.SpawnPoint.CURSOR.label());
    }
}
