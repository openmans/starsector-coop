package coop.campaign;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The journal's decision rules: one live record per mission, a stale revision never wins, a
 * snapshot replaces exactly one owner's subset, and a reward is counted once per mission no matter
 * how many times its completion arrives.
 */
class CoopContactMissionLedgerTest {

    private static final String ME = "player-guest";
    private static final String PARTNER = "player-host";

    private static CoopContactMission record(String missionId, CoopContactMission.State state,
                                             int credits, long revision) {
        return new CoopContactMission(missionId, PARTNER, "Artur", "person-1", "Santiago",
                "hegemony", "NON_PRIORITY", "jangala", "Job " + missionId, state, credits, 100,
                9L, revision, "stage");
    }

    @Test
    void aFreshRecordIsAddedAndItsDuplicateIgnored() {
        CoopContactMissionLedger ledger = new CoopContactMissionLedger();
        CoopContactMission record = record("m1", CoopContactMission.State.ACCEPTED, 1000, 10L);

        assertEquals(CoopContactMissionLedger.Outcome.ADDED, ledger.apply(record, ME).outcome());
        assertEquals(1, ledger.mirrored().size());
        assertEquals(CoopContactMissionLedger.Outcome.IGNORED_STALE,
                ledger.apply(record, ME).outcome());
        assertEquals(1, ledger.mirrored().size());
    }

    @Test
    void completionUpdatesInPlaceAndCountsTheRewardOnce() {
        CoopContactMissionLedger ledger = new CoopContactMissionLedger();
        ledger.apply(record("m1", CoopContactMission.State.ACCEPTED, 1000, 10L), ME);

        CoopContactMission completed = record("m1", CoopContactMission.State.COMPLETED, 25000, 20L);
        assertEquals(CoopContactMissionLedger.Outcome.UPDATED, ledger.apply(completed, ME).outcome());
        assertEquals(CoopContactMission.State.COMPLETED, ledger.entry("m1").state());
        assertEquals(25000, ledger.completedRewardTotal(PARTNER));

        // The same completion again: a reliable replay, a host relay, or a snapshot repeating it.
        assertEquals(CoopContactMissionLedger.Outcome.IGNORED_STALE,
                ledger.apply(completed, ME).outcome());
        assertEquals(25000, ledger.completedRewardTotal(PARTNER),
                "a duplicate completion must not double the tally");
    }

    @Test
    void aLaterCorrectionCannotPayTheSameMissionTwice() {
        CoopContactMissionLedger ledger = new CoopContactMissionLedger();
        ledger.apply(record("m1", CoopContactMission.State.COMPLETED, 25000, 20L), ME);
        ledger.apply(record("m1", CoopContactMission.State.COMPLETED, 40000, 30L), ME);

        assertEquals(40000, ledger.completedRewardTotal(PARTNER),
                "a corrected reward replaces the amount, it does not add a second payment");
    }

    @Test
    void removalLeavesTheCompletedTallyAttributable() {
        CoopContactMissionLedger ledger = new CoopContactMissionLedger();
        ledger.apply(record("m1", CoopContactMission.State.COMPLETED, 30000, 20L), ME);
        CoopContactMission gone = record("m1", CoopContactMission.State.GONE, 30000, 40L);

        assertEquals(CoopContactMissionLedger.Outcome.REMOVED, ledger.apply(gone, ME).outcome());
        assertTrue(ledger.isEmpty());
        assertNull(ledger.entry("m1"));
        assertEquals(30000, ledger.completedRewardTotal(PARTNER),
                "the owner was paid on their side; the mirror keeps the history");
    }

    @Test
    void removalOfSomethingNeverSeenIsANoOp() {
        CoopContactMissionLedger ledger = new CoopContactMissionLedger();
        assertEquals(CoopContactMissionLedger.Outcome.IGNORED_ABSENT,
                ledger.apply(record("m1", CoopContactMission.State.GONE, 0, 10L), ME).outcome());
    }

    @Test
    void ownRecordsAreNeverMirrored() {
        CoopContactMissionLedger ledger = new CoopContactMissionLedger();
        CoopContactMission mine = new CoopContactMission("m1", ME, "Me", "", "", "", "", "", "Job",
                CoopContactMission.State.ACCEPTED, 0, 0, 1L, 10L, "");

        assertEquals(CoopContactMissionLedger.Outcome.IGNORED_OWN,
                ledger.apply(mine, ME).outcome());
        assertTrue(ledger.isEmpty());
        assertEquals(0, ledger.completedRewardTotal(ME));
    }

    @Test
    void snapshotReplacesExactlyTheSendersSubset() {
        CoopContactMissionLedger ledger = new CoopContactMissionLedger();
        ledger.apply(record("keep", CoopContactMission.State.ACCEPTED, 0, 10L), ME);
        ledger.apply(record("drop", CoopContactMission.State.ACCEPTED, 0, 10L), ME);
        CoopContactMission otherOwner = new CoopContactMission("other", "player-3", "Third", "",
                "", "", "", "", "Job", CoopContactMission.State.ACCEPTED, 0, 0, 1L, 10L, "");
        ledger.apply(otherOwner, ME);

        List<CoopContactMissionLedger.Change> changes = ledger.applySnapshot(PARTNER,
                List.of(record("keep", CoopContactMission.State.ACCEPTED, 0, 50L)), ME);

        assertEquals(2, changes.size(), "keep updated + drop removed");
        assertEquals(2, ledger.mirrored().size(),
                "the third player's record is not part of the host's subset");
        assertEquals("other", ledger.mirrored().get(1).missionId());
    }

    @Test
    void snapshotRemovalIsTombstonedAgainstAnOlderReplay() {
        CoopContactMissionLedger ledger = new CoopContactMissionLedger();
        ledger.apply(record("drop", CoopContactMission.State.ACCEPTED, 0, 10L), ME);
        ledger.applySnapshot(PARTNER, List.of(), ME);

        // A reliable replay of the pre-snapshot acceptance must not resurrect the entry.
        assertEquals(CoopContactMissionLedger.Outcome.IGNORED_STALE,
                ledger.apply(record("drop", CoopContactMission.State.ACCEPTED, 0, 10L), ME).outcome());
        assertTrue(ledger.isEmpty());

        // ...but a genuinely new event, with a revision past the snapshot watermark, can.
        assertEquals(CoopContactMissionLedger.Outcome.ADDED,
                ledger.apply(record("drop", CoopContactMission.State.ACCEPTED, 0, 60L), ME).outcome());
    }

    @Test
    void snapshotRejectsAMixedOwnerBatch() {
        CoopContactMissionLedger ledger = new CoopContactMissionLedger();
        CoopContactMission foreign = new CoopContactMission("m1", "player-3", "Third", "", "", "",
                "", "", "Job", CoopContactMission.State.ACCEPTED, 0, 0, 1L, 5L, "");

        assertThrows(IllegalArgumentException.class,
                () -> ledger.applySnapshot(PARTNER, List.of(foreign), ME));
        assertTrue(ledger.isEmpty());
    }

    @Test
    void theSameMissionIdFromTwoOwnersIsTwoEntries() {
        CoopContactMissionLedger ledger = new CoopContactMissionLedger();
        CoopContactMission hostJob = record("same-id", CoopContactMission.State.COMPLETED, 1000, 10L);
        CoopContactMission thirdJob = new CoopContactMission("same-id", "player-3", "Third", "", "",
                "", "", "", "Job", CoopContactMission.State.ACCEPTED, 0, 0, 1L, 10L, "");

        ledger.apply(hostJob, ME);
        ledger.apply(thirdJob, ME);

        assertEquals(2, ledger.mirrored().size());
        assertEquals(CoopContactMission.State.COMPLETED, ledger.entry(PARTNER, "same-id").state());
        assertEquals(CoopContactMission.State.ACCEPTED, ledger.entry("player-3", "same-id").state());
        assertEquals(1000, ledger.completedRewardTotal(PARTNER));
        assertEquals(0, ledger.completedRewardTotal("player-3"));
    }

    @Test
    void snapshotFromAnEmptyOwnerClearsNothingOfTheOthers() {
        CoopContactMissionLedger ledger = new CoopContactMissionLedger();
        ledger.apply(record("m1", CoopContactMission.State.ACCEPTED, 0, 10L), ME);

        assertEquals(List.of(), ledger.applySnapshot("player-3", List.of(), ME));
        assertEquals(1, ledger.mirrored().size());
    }
}
