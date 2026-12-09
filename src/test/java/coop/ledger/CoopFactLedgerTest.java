package coop.ledger;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoopFactLedgerTest {

    private static CoopFact fact(String id, long seq, long at) {
        return new CoopFact(id, CoopFactKind.MISSION_STATUS, seq, at, "jangala", "p=" + id);
    }

    private static List<String> ids(List<CoopFact> facts) {
        return facts.stream().map(CoopFact::id).toList();
    }

    @Test
    void repeatedIdIsDuplicateAndChangesNothing() {
        CoopFactLedger ledger = new CoopFactLedger();
        CoopFact f1 = fact("f1", 1L, 100L);

        assertEquals(CoopFactLedger.AppendResult.APPENDED, ledger.append(f1));
        String hashBefore = ledger.hash();
        long seqBefore = ledger.lastHostSeq();

        assertEquals(CoopFactLedger.AppendResult.DUPLICATE, ledger.append(f1));

        assertEquals(1, ledger.size());
        assertEquals(hashBefore, ledger.hash());
        assertEquals(seqBefore, ledger.lastHostSeq());
        assertEquals(List.of("f1"), ids(ledger.since(0L)));
    }

    @Test
    void arrivalOrderDoesNotChangeReturnedOrder() {
        CoopFactLedger ledger = new CoopFactLedger();

        ledger.append(fact("f3", 3L, 300L));
        ledger.append(fact("f1", 1L, 100L));
        ledger.append(fact("f2", 2L, 200L));

        assertEquals(List.of("f1", "f2", "f3"), ids(ledger.since(0L)));
        assertEquals(List.of("f1", "f2", "f3"), ids(ledger.applyUntil(1_000L)));
        assertEquals(3L, ledger.lastHostSeq());
    }

    @Test
    void applyUntilIncludesTheBoundary() {
        CoopFactLedger ledger = new CoopFactLedger();
        ledger.append(fact("f1", 1L, 100L));
        ledger.append(fact("f2", 2L, 200L));
        ledger.append(fact("f3", 3L, 300L));

        assertEquals(List.of("f1", "f2"), ids(ledger.applyUntil(200L)));
        assertEquals(200L, ledger.watermarkMillis());
        assertTrue(ledger.contains("f1"));
    }

    @Test
    void repeatedApplyUntilIsEmptyUntilANewFactLandsInsideTheWindow() {
        CoopFactLedger ledger = new CoopFactLedger();
        ledger.append(fact("f1", 1L, 100L));
        ledger.append(fact("f2", 2L, 200L));

        assertEquals(2, ledger.applyUntil(200L).size());
        assertTrue(ledger.applyUntil(200L).isEmpty());
        assertEquals(200L, ledger.watermarkMillis());

        // A late fact that belongs inside the applied window is still picked up, exactly once.
        ledger.append(fact("late", 3L, 150L));
        assertEquals(List.of("late"), ids(ledger.applyUntil(200L)));
        assertTrue(ledger.applyUntil(200L).isEmpty());
    }

    @Test
    void applyUntilFollowsHostSequenceNotTimestamp() {
        CoopFactLedger ledger = new CoopFactLedger();
        ledger.append(fact("later", 1L, 500L));
        ledger.append(fact("earliest", 2L, 100L));
        ledger.append(fact("middle", 3L, 300L));

        assertEquals(List.of("earliest"), ids(ledger.applyUntil(100L)));
        assertEquals(List.of("later", "middle"), ids(ledger.applyUntil(1_000L)));
    }

    @Test
    void sinceIsExclusive() {
        CoopFactLedger ledger = new CoopFactLedger();
        ledger.append(fact("f1", 1L, 100L));
        ledger.append(fact("f2", 2L, 200L));
        ledger.append(fact("f3", 3L, 300L));

        assertEquals(List.of("f2", "f3"), ids(ledger.since(1L)));
        assertEquals(List.of("f3"), ids(ledger.since(2L)));
        assertTrue(ledger.since(3L).isEmpty());
    }

    @Test
    void gapsReportMissingSequencesAndFillingClosesThem() {
        CoopFactLedger ledger = new CoopFactLedger();
        ledger.append(fact("f1", 1L, 100L));
        ledger.append(fact("f2", 2L, 200L));
        ledger.append(fact("f4", 4L, 400L));

        assertEquals(List.of(3L), ledger.gaps());

        ledger.append(fact("f3", 3L, 300L));
        assertTrue(ledger.gaps().isEmpty());
    }

    @Test
    void gapsStartAtOneAndIgnoreTheCompactedPrefix() {
        CoopFactLedger ledger = new CoopFactLedger();
        ledger.append(fact("f2", 2L, 200L));
        ledger.append(fact("f4", 4L, 400L));

        assertEquals(List.of(1L, 3L), ledger.gaps());

        ledger.compact(3L);
        assertEquals(List.of(3L), ledger.gaps());
    }

    @Test
    void compactKeepsWatermarkAndHashAndDoesNotResurrectFacts() {
        CoopFactLedger ledger = new CoopFactLedger();
        ledger.append(fact("f1", 1L, 100L));
        ledger.append(fact("f2", 2L, 200L));
        ledger.append(fact("f3", 3L, 300L));
        ledger.append(fact("f4", 4L, 400L));
        assertEquals(4, ledger.applyUntil(1_000L).size());
        String hashBefore = ledger.hash();

        ledger.compact(3L);

        assertEquals(2, ledger.size());
        assertEquals(1_000L, ledger.watermarkMillis());
        assertEquals(4L, ledger.lastHostSeq());
        assertEquals(hashBefore, ledger.hash());
        assertEquals(List.of("f3", "f4"), ids(ledger.since(0L)));
        assertFalse(ledger.contains("f1"));
        assertFalse(ledger.contains("f2"));
        assertTrue(ledger.applyUntil(1_000L).isEmpty());
    }

    @Test
    void redeliveryOfACompactedFactIsDuplicate() {
        CoopFactLedger ledger = new CoopFactLedger();
        CoopFact f1 = fact("f1", 1L, 100L);
        ledger.append(f1);
        ledger.append(fact("f2", 2L, 200L));
        ledger.compact(2L);

        assertEquals(CoopFactLedger.AppendResult.DUPLICATE, ledger.append(f1));
        assertEquals(1, ledger.size());
        assertEquals(List.of("f2"), ids(ledger.since(0L)));
    }

    @Test
    void hashIsStableBetweenRunsAndArrivalOrders() {
        CoopFactLedger forward = new CoopFactLedger();
        forward.append(fact("f1", 1L, 100L));
        forward.append(fact("f2", 2L, 200L));
        forward.append(fact("f3", 3L, 300L));

        CoopFactLedger reversed = new CoopFactLedger();
        reversed.append(fact("f3", 3L, 300L));
        reversed.append(fact("f2", 2L, 200L));
        reversed.append(fact("f1", 1L, 100L));

        assertEquals(forward.hash(), reversed.hash());

        CoopFactLedger sameOrderAgain = new CoopFactLedger();
        sameOrderAgain.append(fact("f1", 1L, 100L));
        sameOrderAgain.append(fact("f2", 2L, 200L));
        sameOrderAgain.append(fact("f3", 3L, 300L));
        assertEquals(forward.hash(), sameOrderAgain.hash());
    }

    @Test
    void hashChangesWithFactContent() {
        CoopFactLedger first = new CoopFactLedger();
        first.append(new CoopFact("f1", CoopFactKind.COLONY_CHANGE, 1L, 100L, "c1", "owner=a"));

        CoopFactLedger second = new CoopFactLedger();
        second.append(new CoopFact("f1", CoopFactKind.COLONY_CHANGE, 1L, 100L, "c1", "owner=b"));

        assertNotEquals(first.hash(), second.hash());
    }

    @Test
    void capRefusesOverflowWithoutChangingState() {
        CoopFactLedger ledger = new CoopFactLedger();
        for (int i = 1; i <= CoopFactLedger.MAX_FACTS; i++) {
            assertEquals(CoopFactLedger.AppendResult.APPENDED, ledger.append(fact("f" + i, i, i)));
        }
        String fullHash = ledger.hash();

        assertEquals(CoopFactLedger.AppendResult.FULL,
                ledger.append(fact("overflow", CoopFactLedger.MAX_FACTS + 1L, 99_999L)));
        assertEquals(CoopFactLedger.MAX_FACTS, ledger.size());
        assertEquals(fullHash, ledger.hash());
        assertFalse(ledger.contains("overflow"));

        // Compaction is the explicit way out: it frees the prefix and the next append lands.
        ledger.compact(2_049L);
        assertEquals(CoopFactLedger.MAX_FACTS / 2, ledger.size());
        assertEquals(CoopFactLedger.AppendResult.APPENDED,
                ledger.append(fact("afterCompact", 5_000L, 5_000L)));
    }

    @Test
    void resetClearsFactsWatermarkSequenceAndHash() {
        CoopFactLedger ledger = new CoopFactLedger();
        ledger.append(fact("f1", 1L, 100L));
        ledger.append(fact("f2", 2L, 200L));
        ledger.applyUntil(500L);

        ledger.reset();

        assertEquals(0, ledger.size());
        assertEquals(0L, ledger.watermarkMillis());
        assertEquals(0L, ledger.lastHostSeq());
        assertFalse(ledger.contains("f1"));
        assertTrue(ledger.gaps().isEmpty());
        assertTrue(ledger.since(0L).isEmpty());

        CoopFactLedger fresh = new CoopFactLedger();
        assertEquals(fresh.hash(), ledger.hash());

        assertEquals(CoopFactLedger.AppendResult.APPENDED, ledger.append(fact("again", 1L, 10L)));
        assertEquals(List.of("again"), ids(ledger.applyUntil(10L)));
    }

    @Test
    void negativeApplyUntilBoundaryDoesNothing() {
        CoopFactLedger ledger = new CoopFactLedger();
        ledger.append(fact("f1", 1L, 0L));

        assertTrue(ledger.applyUntil(-1L).isEmpty());
        assertEquals(0L, ledger.watermarkMillis());
        assertEquals(List.of("f1"), ids(ledger.applyUntil(0L)));
    }
}
