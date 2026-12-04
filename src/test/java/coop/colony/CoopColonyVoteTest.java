package coop.colony;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R10.6: the destructive-action consent state machine and its deadline. */
class CoopColonyVoteTest {

    private static CoopColonyVote openAt(CoopColonyVote vote, long now) {
        vote.open("host:1", CoopColonyVote.Kind.DEMOLISH_INDUSTRY, "market_eos",
                "industry removed: heavyindustry", "host", "Host", now);
        return vote;
    }

    @Test
    void anApprovalShipsTheAction() {
        CoopColonyVote vote = openAt(new CoopColonyVote(), 1_000L);

        assertTrue(vote.isPending());
        assertEquals("industry removed: heavyindustry", vote.pending().subject());
        assertEquals(CoopColonyVote.Outcome.APPROVED, vote.respond("host:1", true, 2_000L));
        assertFalse(vote.isPending());
    }

    @Test
    void aRefusalCancelsIt() {
        CoopColonyVote vote = openAt(new CoopColonyVote(), 1_000L);

        assertEquals(CoopColonyVote.Outcome.REJECTED, vote.respond("host:1", false, 2_000L));
        assertFalse(vote.isPending());
    }

    @Test
    void aReplyAfterTheDeadlineIsExpiredNotApproved() {
        CoopColonyVote vote = openAt(new CoopColonyVote(), 1_000L);

        long deadline = 1_000L + CoopColonyVote.DEFAULT_TIMEOUT_MILLIS;
        assertEquals(CoopColonyVote.Outcome.EXPIRED, vote.respond("host:1", true, deadline));
        assertFalse(vote.isPending());
    }

    @Test
    void aSilentPartnerExpiresTheProposalOnce() {
        CoopColonyVote vote = new CoopColonyVote();
        vote.open("host:1", CoopColonyVote.Kind.LEAVE_COLONY, "market_eos", "",
                "host", "Host", 10_000L, 5_000L);

        List<CoopColonyVote.Proposal> expired =
                vote.expire(10_000L + 5_000L);

        assertEquals(1, expired.size());
        assertEquals("leave colony", expired.get(0).subject());
        assertFalse(vote.isPending());
        assertTrue(vote.expire(10_000L + 6_000L).isEmpty(), "only reported once");
    }

    @Test
    void oneProposalAtATime() {
        CoopColonyVote vote = openAt(new CoopColonyVote(), 1_000L);

        assertNull(vote.open("host:2", CoopColonyVote.Kind.BURN_MARKET, "market_other", "",
                "host", "Host", 1_500L));
        assertEquals("host:1", vote.pending().id());
    }

    @Test
    void anUnknownIdIsNotAnAnswer() {
        CoopColonyVote vote = openAt(new CoopColonyVote(), 1_000L);

        assertEquals(CoopColonyVote.Outcome.UNKNOWN, vote.respond("nope", true, 2_000L));
        assertTrue(vote.isPending(), "a stranger's reply must not clear the real proposal");
    }

    @Test
    void theCountdownRoundsUpAndNeverGoesNegative() {
        CoopColonyVote.Proposal proposal = new CoopColonyVote.Proposal("id",
                CoopColonyVote.Kind.DEMOLISH_INDUSTRY, "m", "detail", "host", "Host",
                1_000L, 31_000L);

        assertEquals(30, proposal.remainingSeconds(1_000L));
        assertEquals(1, proposal.remainingSeconds(30_500L));
        assertEquals(0, proposal.remainingSeconds(40_000L));
        assertTrue(proposal.expired(31_000L));
        assertFalse(proposal.expired(30_999L));
    }

    @Test
    void theKindNamesTheSubjectWhenNoDetailWasGiven() {
        CoopColonyVote.Proposal proposal = new CoopColonyVote.Proposal("id",
                CoopColonyVote.Kind.REMOVE_AI_CORE, "m", "", "host", "Host", 0L, 1L);
        assertNotNull(proposal.subject());
        assertEquals("remove AI core", proposal.subject());
    }
}
