package coop.pvp;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R5: seat &rarr; team, and the one conversion that makes the guest's arena read "mine" and
 * "theirs" the right way round.
 */
class CoopPvpSidesTest {

    private static final CoopPvpSetup SETUP =
            CoopPvpSetup.create("arena-1", "host", "guest-1", "hound_Standard", "wolf_Standard");

    @Test
    void seatsCarryTheirOwnTeamAndHull() {
        List<CoopPvpSides.Seat> seats = List.of(
                new CoopPvpSides.Seat(4, "guest-1", SETUP.guestTeam()),
                new CoopPvpSides.Seat(7, "host", SETUP.hostTeam()));

        Map<Integer, Integer> teams = CoopPvpSides.seatTeams(seats);
        assertEquals(2, teams.size());
        assertEquals(SETUP.guestTeam(), CoopPvpSides.teamOfHull(teams, 4));
        assertEquals(SETUP.hostTeam(), CoopPvpSides.teamOfHull(teams, 7));
        assertEquals(CoopPvpSetup.TEAM_UNKNOWN, CoopPvpSides.teamOfHull(teams, 99));
        assertEquals(Set.of(4), CoopPvpSides.hullsOfTeam(seats, SETUP.guestTeam()));
        assertEquals(Set.of(7), CoopPvpSides.hullsOfTeam(seats, SETUP.hostTeam()));
        assertEquals(List.of("guest-1", "host"), CoopPvpSides.pilots(seats));
    }

    @Test
    void aSeatWithoutAHullIsKeptOffTheHullMapButStillNamed() {
        List<CoopPvpSides.Seat> seats = List.of(
                new CoopPvpSides.Seat(0, "guest-1", SETUP.guestTeam()),
                new CoopPvpSides.Seat(3, "guest-1", SETUP.guestTeam()));
        Map<Integer, Integer> teams = CoopPvpSides.seatTeams(seats);
        assertEquals(1, teams.size(), "the late seat has no hull to map yet");
        assertTrue(teams.containsKey(3));
        assertEquals(List.of("guest-1"), CoopPvpSides.pilots(seats));
    }

    @Test
    void aSeatOnAnUnknownTeamIsNotPutOnAHull() {
        Map<Integer, Integer> teams = CoopPvpSides.seatTeams(List.of(
                new CoopPvpSides.Seat(5, "stranger", CoopPvpSetup.TEAM_UNKNOWN),
                new CoopPvpSides.Seat(6, "guest-1", SETUP.guestTeam())));
        assertEquals(Set.of(6), teams.keySet());
    }

    @Test
    void theLastSeatForAHullWins() {
        Map<Integer, Integer> teams = CoopPvpSides.seatTeams(List.of(
                new CoopPvpSides.Seat(9, "host", SETUP.hostTeam()),
                new CoopPvpSides.Seat(9, "guest-1", SETUP.guestTeam())));
        assertEquals(SETUP.guestTeam(), CoopPvpSides.teamOfHull(teams, 9));
    }

    @Test
    void theLocalSideConversionFlipsOnlyForTheGuest() {
        assertEquals(0, CoopPvpSides.localSideFor(SETUP, 0, SETUP.hostTeam()));
        assertEquals(1, CoopPvpSides.localSideFor(SETUP, 1, SETUP.hostTeam()));
        assertEquals(1, CoopPvpSides.localSideFor(SETUP, 0, SETUP.guestTeam()));
        assertEquals(0, CoopPvpSides.localSideFor(SETUP, 1, SETUP.guestTeam()));
        // Not PvP: the streamed owner is already the local side.
        assertEquals(1, CoopPvpSides.localSideFor(null, 1, SETUP.guestTeam()));
    }

    @Test
    void teamValidityIsTheTwoDistinctSidesRule() {
        assertTrue(CoopPvpSides.isTeam(0));
        assertTrue(CoopPvpSides.isTeam(1));
        assertFalse(CoopPvpSides.isTeam(-1));
        assertFalse(CoopPvpSides.isTeam(2));
        assertTrue(CoopPvpSides.isTwoSided(0, 1));
        assertTrue(CoopPvpSides.isTwoSided(1, 0));
        assertFalse(CoopPvpSides.isTwoSided(0, 0));
        assertFalse(CoopPvpSides.isTwoSided(0, 5));
    }

    @Test
    void ownerToTeamMatchesTheSetup() {
        assertEquals(SETUP.hostTeam(), CoopPvpSides.teamForOwner(0, SETUP.hostTeam(), SETUP.guestTeam()));
        assertEquals(SETUP.guestTeam(), CoopPvpSides.teamForOwner(1, SETUP.hostTeam(), SETUP.guestTeam()));
        assertEquals(CoopPvpSetup.TEAM_UNKNOWN,
                CoopPvpSides.teamForOwner(2, SETUP.hostTeam(), SETUP.guestTeam()));
    }

    @Test
    void describeNamesEveryPilotAndItsSeat() {
        String line = CoopPvpSides.describe(List.of(
                new CoopPvpSides.Seat(4, "guest-1", 1),
                new CoopPvpSides.Seat(0, "", 0)));
        assertTrue(line.contains("guest-1=1(4)"), line);
        assertTrue(line.contains("<unnamed>=0(-)"), line);
        assertEquals("none", CoopPvpSides.describe(List.of()));
    }
}
