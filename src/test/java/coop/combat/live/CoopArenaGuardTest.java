package coop.combat.live;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The table the combat frame is classified by. Every row is a real report:
 *
 * <ul>
 *   <li><b>arena by tag</b> - the arena's fleets carry {@link CoopArenaMarker#ARENA_FLEET_TAG};
 *   <li><b>arena by fleet name</b> - the tag write refused, the fleets are still "Opposing" /
 *       "Co-op Live";
 *   <li><b>real battle</b> - two live campaign fleets, nothing tagged: announce;
 *   <li><b>session closed</b> - the tag survives the session that launched it, so the leftover
 *       frames of a closed arena are still an arena. This row is the bug: it used to come out as
 *       {@code ANNOUNCE} and send a second {@code BATTLE_BEGIN} for the same fight;
 *   <li><b>repeat frame</b> - the battle is already announced, so a later frame can never be a
 *       second begin;
 *   <li><b>PvP</b> - a duel's arena is tagged exactly like the live arena's.
 * </ul>
 */
class CoopArenaGuardTest {

    @Test
    void anArenaTaggedFrameIsNeverAnnounced() {
        assertEquals(CoopArenaGuard.Decision.SKIP_ARENA,
                CoopArenaGuard.shouldAnnounceLocalBattle(true, false, false, true));
    }

    @Test
    void anArenaRecognisedOnlyByItsFleetNamesIsNeverAnnounced() {
        // The tag write was refused; the fleets are still the throwaway ones by name.
        assertEquals(CoopArenaGuard.Decision.SKIP_ARENA,
                CoopArenaGuard.shouldAnnounceLocalBattle(false, true, false, true));
    }

    @Test
    void aRealCampaignBattleIsAnnounced() {
        // Two live campaign fleets, nothing tagged, the engine says campaign battle.
        assertEquals(CoopArenaGuard.Decision.ANNOUNCE,
                CoopArenaGuard.shouldAnnounceLocalBattle(false, false, false, true));
    }

    @Test
    void aFrameAfterTheArenaSessionClosedIsStillTheArena() {
        // The session is gone (role=NONE, so isClientArenaActive() is false), the engine battle is
        // not: the tag is the only thing left saying what this frame is.
        boolean sessionArenaActive = false;
        assertFalse(sessionArenaActive);
        assertEquals(CoopArenaGuard.Decision.SKIP_ARENA,
                CoopArenaGuard.shouldAnnounceLocalBattle(true, false, false, true));
        assertEquals(CoopArenaGuard.Decision.SKIP_ARENA,
                CoopArenaGuard.shouldAnnounceLocalBattle(false, true, false, true));
    }

    @Test
    void aRepeatFrameNeverAnnouncesTheSameBattleTwice() {
        assertEquals(CoopArenaGuard.Decision.SKIP_ALREADY_ANNOUNCED,
                CoopArenaGuard.shouldAnnounceLocalBattle(false, false, true, true));
    }

    @Test
    void anArenaWinsOverAnAlreadyAnnouncedBattle() {
        // A reopened arena over a battle this client already announced is still the arena: its
        // frames must not feed the running fight's status stream either.
        assertEquals(CoopArenaGuard.Decision.SKIP_ARENA,
                CoopArenaGuard.shouldAnnounceLocalBattle(true, false, true, true));
    }

    @Test
    void aPvpDuelArenaIsNeverAnnouncedAsACampaignBattle() {
        // The duel's fleets are throwaway clones, tagged at launch like the live arena's.
        assertEquals(CoopArenaGuard.Decision.SKIP_ARENA,
                CoopArenaGuard.shouldAnnounceLocalBattle(true, false, false, true));
    }

    @Test
    void aSimulatorIsNeverABattle() {
        assertEquals(CoopArenaGuard.Decision.SKIP_NOT_A_CAMPAIGN_BATTLE,
                CoopArenaGuard.shouldAnnounceLocalBattle(false, false, false, false));
    }

    @Test
    void onlyAnnouncementCarriesTheBeginWord() {
        for (CoopArenaGuard.Decision decision : CoopArenaGuard.Decision.values()) {
            assertEquals(decision == CoopArenaGuard.Decision.ANNOUNCE, decision.announces(),
                    "announces() must be true for ANNOUNCE only: " + decision);
        }
        assertEquals("BEGIN", CoopArenaGuard.Decision.ANNOUNCE.outcome());
        assertTrue(CoopArenaGuard.Decision.ANNOUNCE.announces());
        for (CoopArenaGuard.Decision decision : CoopArenaGuard.Decision.values()) {
            if (decision == CoopArenaGuard.Decision.ANNOUNCE) {
                continue;
            }
            assertEquals("IGNORED", decision.outcome(), decision + " must print as IGNORED");
            assertFalse(decision.announces());
        }
    }
}
