package coop.ledger;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavior pin for {@link CoopFactCatchUp}: after a reconnect the host sends only what the peer
 * missed, in host order, at most a cap per batch, and never replays an acknowledged fact.
 */
class CoopFactCatchUpTest {

    private static CoopFact fact(String id, long seq) {
        return new CoopFact(id, CoopFactKind.MISSION_STATUS, seq, seq * 100L, "jangala", "p=" + id);
    }

    private static List<String> ids(List<CoopFact> facts) {
        return facts.stream().map(CoopFact::id).toList();
    }

    private static CoopFactLedger ledgerWith(int count) {
        CoopFactLedger ledger = new CoopFactLedger();
        for (long i = 1L; i <= count; i++) {
            ledger.append(fact("f" + i, i));
        }
        return ledger;
    }

    @Test
    void plansNothingWhenThePeerIsAtTheHeadOrTheJournalIsEmpty() {
        CoopFactCatchUp empty = new CoopFactCatchUp(new CoopFactLedger());
        assertTrue(empty.plan(0L, 10).isEmpty());
        assertTrue(empty.plan(7L, 10).isEmpty());

        CoopFactCatchUp planner = new CoopFactCatchUp(ledgerWith(3));
        assertTrue(planner.plan(3L, 10).isEmpty(), "peer at the head needs nothing");
        assertTrue(planner.plan(99L, 10).isEmpty(), "a peer ahead of us needs nothing");
    }

    @Test
    void replaysOnlyWhatThePeerMissedInHostOrder() {
        CoopFactLedger ledger = new CoopFactLedger();
        ledger.append(fact("f3", 3L));
        ledger.append(fact("f1", 1L));
        ledger.append(fact("f2", 2L));
        CoopFactCatchUp planner = new CoopFactCatchUp(ledger);

        assertEquals(List.of("f1", "f2", "f3"), ids(planner.plan(0L, 10)));
        assertEquals(List.of("f2", "f3"), ids(planner.plan(1L, 10)));
        assertEquals(List.of("f1", "f2", "f3"), ids(planner.plan(-5L, 10)),
                "a negative watermark means 'from the start'");
    }

    @Test
    void planningTwiceReturnsTheSameBatchAndApplyingItTwiceChangesNothing() {
        CoopFactCatchUp planner = new CoopFactCatchUp(ledgerWith(3));

        List<CoopFact> first = planner.plan(1L, 10);
        List<CoopFact> second = planner.plan(1L, 10);
        assertEquals(ids(first), ids(second));

        // The peer dedupes by id, so the second delivery is a no-op, not a duplicate apply.
        CoopFactLedger peer = new CoopFactLedger();
        for (CoopFact received : first) {
            assertEquals(CoopFactLedger.AppendResult.APPENDED, peer.append(received));
        }
        for (CoopFact received : second) {
            assertEquals(CoopFactLedger.AppendResult.DUPLICATE, peer.append(received));
        }
        assertEquals(2, peer.size());
        assertEquals(List.of("f2", "f3"), ids(peer.since(0L)));

        // Planning does not consume the batch: an unacknowledged fact is offered again.
        assertEquals(ids(first), ids(planner.plan(1L, 10)));
        assertEquals(0L, planner.acknowledgedSeq());
    }

    @Test
    void peerBehindACompactedPrefixHasAnUnfillableGap() {
        CoopFactLedger ledger = ledgerWith(4);
        ledger.compact(3L); // f1, f2 folded into the anchor and gone
        CoopFactCatchUp planner = new CoopFactCatchUp(ledger);

        assertTrue(planner.hasGap(0L));
        assertTrue(planner.hasGap(1L), "the peer never saw f2 and it can no longer be sent");
        assertFalse(planner.hasGap(2L), "everything after the peer's watermark is still retained");
        assertFalse(planner.hasGap(3L));

        // The planner still ships every retained fact after the peer's watermark.
        assertEquals(List.of("f3", "f4"), ids(planner.plan(1L, 10)));
    }

    @Test
    void anAcknowledgementAboveTheCompactedPrefixClosesTheGap() {
        CoopFactLedger ledger = ledgerWith(4);
        ledger.compact(3L);
        CoopFactCatchUp planner = new CoopFactCatchUp(ledger);
        assertTrue(planner.hasGap(1L));

        planner.acknowledge(2L);
        assertFalse(planner.hasGap(1L), "the peer reported it already has everything that was pruned");
        assertFalse(planner.hasGap(0L));
    }

    @Test
    void capIsRespectedWithoutSkippingAnyFact() {
        CoopFactCatchUp planner = new CoopFactCatchUp(ledgerWith(5));

        List<CoopFact> batch = planner.plan(0L, 2);
        assertEquals(List.of("f1", "f2"), ids(batch), "a capped batch starts at the oldest missed fact");
        planner.acknowledge(batch.get(batch.size() - 1).hostSeq());

        batch = planner.plan(0L, 2);
        assertEquals(List.of("f3", "f4"), ids(batch));
        planner.acknowledge(batch.get(batch.size() - 1).hostSeq());

        assertEquals(List.of("f5"), ids(planner.plan(0L, 2)));
        planner.acknowledge(5L);
        assertTrue(planner.plan(0L, 2).isEmpty());

        assertTrue(planner.plan(0L, 0).isEmpty(), "a zero cap sends nothing");
        assertTrue(planner.plan(0L, 1).isEmpty());
    }

    @Test
    void aStalePeerWatermarkNeverReplaysAnAcknowledgedFact() {
        CoopFactCatchUp planner = new CoopFactCatchUp(ledgerWith(4));

        planner.acknowledge(3L);

        // The reconnecting peer reports an older watermark; the acknowledgement wins.
        assertEquals(List.of("f4"), ids(planner.plan(1L, 10)));
        assertEquals(List.of("f4"), ids(planner.plan(0L, 10)));

        // Acknowledgement is monotonic: a stale ack changes nothing.
        planner.acknowledge(2L);
        assertEquals(3L, planner.acknowledgedSeq());
        assertEquals(List.of("f4"), ids(planner.plan(0L, 10)));

        planner.acknowledge(4L);
        assertTrue(planner.plan(0L, 10).isEmpty());
    }

    @Test
    void rejectsANullLedgerAndANegativeCap() {
        assertThrows(IllegalArgumentException.class, () -> new CoopFactCatchUp(null));

        CoopFactCatchUp planner = new CoopFactCatchUp(ledgerWith(1));
        assertThrows(IllegalArgumentException.class, () -> planner.plan(0L, -1));
    }
}
