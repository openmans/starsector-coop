package coop.pvp;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R5: the shape of a PvP arena, pinned as a table.
 *
 * <p>Two players, two teams, one hull each. Everything the rest of the arena reads about "who is
 * who" comes from this record, so the interesting cases are the ones where a field is missing or the
 * two sides are the same: those must repair to a real duel or refuse, never produce a fight with two
 * pilots on one side.
 */
class CoopPvpSetupTest {

    private static CoopPvpSetup setup() {
        return CoopPvpSetup.create("arena-1", "host", "guest-1", "hound_Standard", "wolf_Standard");
    }

    @Test
    void theOrdinaryShapeIsTwoDifferentPlayersOnTwoDifferentTeams() {
        CoopPvpSetup setup = setup();
        assertTrue(setup.isValid());
        assertEquals(CoopPvpSetup.TEAM_A, setup.hostTeam());
        assertEquals(CoopPvpSetup.TEAM_B, setup.guestTeam());
        assertEquals(CoopPvpSetup.TEAM_A, setup.teamOf("host"));
        assertEquals(CoopPvpSetup.TEAM_B, setup.teamOf("guest-1"));
        assertEquals(CoopPvpSetup.TEAM_UNKNOWN, setup.teamOf("stranger"));
        assertEquals(CoopPvpSetup.TEAM_UNKNOWN, setup.teamOf(""));
        assertEquals(CoopPvpSetup.TEAM_UNKNOWN, setup.teamOf(null));
        assertEquals(CoopPvpSetup.DEFAULT_TIME_LIMIT_SECONDS, setup.timeLimitSeconds());
    }

    @Test
    void aSetupThatPutsBothPilotsOnOneSideIsRepairedRatherThanTrusted() {
        CoopPvpSetup same = new CoopPvpSetup("a", "host", "guest-1", "h", "w",
                CoopPvpSetup.TEAM_B, CoopPvpSetup.TEAM_B, 60L);
        assertNotEquals(same.hostTeam(), same.guestTeam(),
                "two pilots on one side is not a duel; the pair must be split");
        assertEquals(CoopPvpSetup.TEAM_A, same.hostTeam());
        assertEquals(CoopPvpSetup.TEAM_B, same.guestTeam());
        assertTrue(CoopPvpSides.isTwoSided(same.hostTeam(), same.guestTeam()));
    }

    @Test
    void aMissingPlayerIsNotAValidDuel() {
        assertFalse(new CoopPvpSetup("a", "", "guest-1", "h", "w", 0, 1, 60L).isValid());
        assertFalse(new CoopPvpSetup("a", "host", "", "h", "w", 0, 1, 60L).isValid());
        assertFalse(new CoopPvpSetup("a", "host", "host", "h", "w", 0, 1, 60L).isValid(),
                "a player cannot duel themselves");
    }

    @Test
    void theTimeLimitIsDefaultedAndClamped() {
        assertEquals(CoopPvpSetup.DEFAULT_TIME_LIMIT_SECONDS,
                new CoopPvpSetup("a", "host", "guest", "h", "w", 0, 1, 0L).timeLimitSeconds());
        assertEquals(CoopPvpSetup.DEFAULT_TIME_LIMIT_SECONDS,
                new CoopPvpSetup("a", "host", "guest", "h", "w", 0, 1, -5L).timeLimitSeconds());
        assertEquals(CoopPvpSetup.MIN_TIME_LIMIT_SECONDS,
                new CoopPvpSetup("a", "host", "guest", "h", "w", 0, 1, 1L).timeLimitSeconds());
        assertEquals(CoopPvpSetup.MAX_TIME_LIMIT_SECONDS,
                new CoopPvpSetup("a", "host", "guest", "h", "w", 0, 1, 99_999L).timeLimitSeconds());
    }

    @Test
    void teamOfOwnerMapsTheTwoEngineSidesAndNothingElse() {
        CoopPvpSetup setup = setup();
        assertEquals(CoopPvpSetup.TEAM_A, setup.teamOfOwner(0));
        assertEquals(CoopPvpSetup.TEAM_B, setup.teamOfOwner(1));
        assertEquals(CoopPvpSetup.TEAM_UNKNOWN, setup.teamOfOwner(2));
        assertEquals(CoopPvpSetup.TEAM_UNKNOWN, setup.teamOfOwner(-1));
    }

    @Test
    void theGuestSeesItsOwnHullOnSideZeroAndTheHostsOnSideOne() {
        CoopPvpSetup setup = setup();
        // On the guest's machine the streamed owner 1 is its own fleet: local side 0.
        assertEquals(0, setup.localSideFor(1, setup.guestTeam()));
        // ...and the host's hulls (owner 0) are the enemy: local side 1.
        assertEquals(1, setup.localSideFor(0, setup.guestTeam()));
        // On the host's machine the stream is already in local numbering.
        assertEquals(0, setup.localSideFor(0, setup.hostTeam()));
        assertEquals(1, setup.localSideFor(1, setup.hostTeam()));
        // An owner this arena does not know is passed through rather than guessed at.
        assertEquals(2, setup.localSideFor(2, setup.guestTeam()));
    }

    @Test
    void opponentAndVariantFollowTheTeams() {
        CoopPvpSetup setup = setup();
        assertEquals(CoopPvpSetup.TEAM_B, setup.opponentOf(setup.hostTeam()));
        assertEquals(CoopPvpSetup.TEAM_A, setup.opponentOf(setup.guestTeam()));
        assertEquals(CoopPvpSetup.TEAM_UNKNOWN, setup.opponentOf(7));
        assertEquals("hound_Standard", setup.variantOf(setup.hostTeam()));
        assertEquals("wolf_Standard", setup.variantOf(setup.guestTeam()));
        assertEquals("", setup.variantOf(9));
    }

    @Test
    void mirroringSwapsThePlayersButKeepsTheSameTwoSides() {
        CoopPvpSetup setup = setup();
        CoopPvpSetup mirrored = setup.mirrored();
        assertEquals("guest-1", mirrored.hostPlayerId());
        assertEquals("host", mirrored.guestPlayerId());
        assertEquals(CoopPvpSetup.TEAM_B, mirrored.hostTeam());
        assertEquals(CoopPvpSetup.TEAM_A, mirrored.guestTeam());
        assertEquals(setup.arenaId(), mirrored.arenaId());
        assertEquals(setup.timeLimitSeconds(), mirrored.timeLimitSeconds());
        assertTrue(CoopPvpSides.isTwoSided(mirrored.hostTeam(), mirrored.guestTeam()));
    }
}
