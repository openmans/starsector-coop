package coop.colony;

import coop.campaign.CoopCreditTransfer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R10.2: the contributions ledger and the "return half" arithmetic. */
class CoopColonyLedgerTest {

    private static final String MARKET = "market_eos";

    @Test
    void contributionsAreTotalledPerColonyAndPerPlayer() {
        CoopColonyLedger ledger = new CoopColonyLedger();
        ledger.record("a", MARKET, "host", "Host", 60_000L, CoopColonyLedger.Kind.BUILD, 1L);
        ledger.record("b", MARKET, "host", "Host", 40_000L, CoopColonyLedger.Kind.UPGRADE, 2L);
        ledger.record("c", MARKET, "guest", "Guest", 30_000L, CoopColonyLedger.Kind.BUILD, 3L);
        ledger.record("d", "market_other", "guest", "Guest", 90_000L,
                CoopColonyLedger.Kind.BUILD, 4L);

        assertEquals(100_000L, ledger.totalFor(MARKET, "host"));
        assertEquals(30_000L, ledger.totalFor(MARKET, "guest"));
        CoopColonyLedger.Totals totals = ledger.totalsFor(MARKET, "host", "guest");
        assertEquals(100_000L, totals.local());
        assertEquals(30_000L, totals.partner());
        assertEquals(130_000L, totals.total());
        assertEquals(3, ledger.entriesFor(MARKET).size());
    }

    @Test
    void theSameKeyIsRecordedOnce() {
        CoopColonyLedger ledger = new CoopColonyLedger();

        assertTrue(ledger.record("report:1|0", MARKET, "host", "Host", 5_000L,
                CoopColonyLedger.Kind.BUILD, 1L));
        assertFalse(ledger.record("report:1|0", MARKET, "host", "Host", 5_000L,
                CoopColonyLedger.Kind.BUILD, 1L), "a re-delivered report must not double-count");
        assertEquals(5_000L, ledger.totalFor(MARKET, "host"));
        assertEquals(1, ledger.size());
    }

    @Test
    void halfOfAnOddAmountRoundsDown() {
        assertEquals(0L, CoopColonyLedger.halfOf(1L));
        assertEquals(2L, CoopColonyLedger.halfOf(5L));
        assertEquals(0L, CoopColonyLedger.halfOf(0L));
        assertEquals(0L, CoopColonyLedger.halfOf(-50L));
    }

    @Test
    void theRefundPaysHalfOfThePartnersOwnInvestment() {
        CoopColonyLedger ledger = new CoopColonyLedger();
        ledger.record("a", MARKET, "guest", "Guest", 12_500L, CoopColonyLedger.Kind.BUILD, 1L);

        assertEquals(6_250, ledger.halfRefundFor(MARKET, "guest"));
        assertEquals(0, ledger.halfRefundFor(MARKET, "host"), "nothing to return for a non-payer");
    }

    @Test
    void aRefundEntryReducesWhatIsLeftToReturn() {
        CoopColonyLedger ledger = new CoopColonyLedger();
        ledger.record("a", MARKET, "guest", "Guest", 10_000L, CoopColonyLedger.Kind.BUILD, 1L);
        assertEquals(5_000, ledger.halfRefundFor(MARKET, "guest"));

        ledger.record("refund:1", MARKET, "guest", "Guest", -5_000L,
                CoopColonyLedger.Kind.REFUND, 2L);

        assertEquals(5_000L, ledger.totalFor(MARKET, "guest"));
        assertEquals(2_500, ledger.halfRefundFor(MARKET, "guest"));
    }

    @Test
    void theGrantIsClampedToWhatOneTransferMessageCanCarry() {
        assertEquals(CoopCreditTransfer.MAX_AMOUNT,
                CoopColonyLedger.clampGrant(CoopCreditTransfer.MAX_AMOUNT + 1_000L));
        assertEquals(0, CoopColonyLedger.clampGrant(0L));
        assertEquals(0, CoopColonyLedger.clampGrant(-3L));
        assertEquals(1_234, CoopColonyLedger.clampGrant(1_234L));
    }

    @Test
    void aClearedLedgerForgetsEverything() {
        CoopColonyLedger ledger = new CoopColonyLedger();
        ledger.record("a", MARKET, "host", "Host", 1L, CoopColonyLedger.Kind.BUILD, 1L);

        ledger.clear();

        assertEquals(0, ledger.size());
        assertEquals(0L, ledger.totalFor(MARKET, "host"));
    }

    @Test
    void figuresAreGroupedForReading() {
        assertEquals("0", CoopColonyLedger.format(0L));
        assertEquals("999", CoopColonyLedger.format(999L));
        assertEquals("1 000", CoopColonyLedger.format(1_000L));
        assertEquals("12 500", CoopColonyLedger.format(12_500L));
        assertEquals("-12 500", CoopColonyLedger.format(-12_500L));
    }
}
