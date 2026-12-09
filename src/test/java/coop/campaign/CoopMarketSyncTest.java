package coop.campaign;

import com.fs.starfarer.api.impl.campaign.ids.Submarkets;
import coop.net.CoopMessages;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoopMarketSyncTest {

    private static final String OPEN = Submarkets.SUBMARKET_OPEN;
    private static final String STORAGE = Submarkets.SUBMARKET_STORAGE;

    private static CoopMarketSync.StockItem commodity(String id, int qty) {
        return new CoopMarketSync.StockItem(CoopMarketSync.ItemKind.COMMODITY, id, qty, 100f);
    }

    @Test
    void guestRendersHostMarketContents() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(commodity("supplies", 500),
                new CoopMarketSync.StockItem(CoopMarketSync.ItemKind.SHIP, "ship-1", 1, 50000f)));

        assertEquals(2, sync.contents("jangala", OPEN).size());
        assertEquals(500, sync.item("jangala", OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies").quantity());
    }

    @Test
    void buyTransactionDecrementsCanonicalStock() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(commodity("supplies", 500)));

        List<CoopMarketSync.StockItem> updated = sync.applyTransaction(
                new CoopMarketSync.Transaction("jangala", OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies", 120, 100f));

        assertEquals(1, updated.size());
        assertEquals(380, sync.item("jangala", OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies").quantity());
    }

    @Test
    void sellTransactionIncrementsStock() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(commodity("supplies", 500)));

        sync.applyTransaction(new CoopMarketSync.Transaction(
                "jangala", OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies", -50, 100f));

        assertEquals(550, sync.item("jangala", OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies").quantity());
    }

    @Test
    void buyingUniqueShipRemovesListing() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(
                new CoopMarketSync.StockItem(CoopMarketSync.ItemKind.SHIP, "ship-1", 1, 50000f)));

        sync.applyTransaction(new CoopMarketSync.Transaction(
                "jangala", OPEN, CoopMarketSync.ItemKind.SHIP, "ship-1", 1, 50000f));

        assertNull(sync.item("jangala", OPEN, CoopMarketSync.ItemKind.SHIP, "ship-1"));
        assertEquals(0, sync.contents("jangala", OPEN).size());
    }

    @Test
    void stockEncodingRoundTrips() {
        List<CoopMarketSync.StockItem> items = List.of(
                commodity("supplies", 500),
                new CoopMarketSync.StockItem(CoopMarketSync.ItemKind.WEAPON, "heavymg", 4, 1200.5f),
                new CoopMarketSync.StockItem(CoopMarketSync.ItemKind.OFFICER, "officer-7", 1, 0f));
        List<CoopMarketSync.StockItem> back = CoopMarketSync.decodeStock(CoopMarketSync.encodeStock(items));

        assertEquals(3, back.size());
        assertEquals(CoopMarketSync.ItemKind.WEAPON, back.get(1).kind());
        assertEquals("heavymg", back.get(1).itemId());
        assertEquals(4, back.get(1).quantity());
        assertEquals(1200.5f, back.get(1).unitPrice());
    }

    @Test
    void stockEncodingCarriesThePerKindDetailBlob() {
        String detail = "member-1|ISS Hope|hound_Standard|hound_dhull|0.4000|0|0|dmod_engine||||||";
        List<CoopMarketSync.StockItem> back = CoopMarketSync.decodeStock(CoopMarketSync.encodeStock(
                List.of(commodity("supplies", 500),
                        new CoopMarketSync.StockItem(CoopMarketSync.ItemKind.SHIP, "member-1", 1, 0f, detail))));

        assertEquals("", back.get(0).detail(), "fungible lines carry no detail");
        assertEquals(detail, back.get(1).detail());
    }

    @Test
    void aStockLineMissingTheDetailFieldIsRejected() {
        // Fail loudly rather than shifting fields: a 4-field line is a stale-build sender, and silently
        // reading unitPrice as the detail would corrupt every listing after it.
        assertThrows(IllegalArgumentException.class,
                () -> CoopMarketSync.decodeStock("1\nSHIP|member-1|1|0.0"));
    }

    @Test
    void aSoldBackShipCarriesItsDetailIntoTheCanonicalStock() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of());

        sync.applyTransaction(new CoopMarketSync.Transaction("jangala", OPEN,
                CoopMarketSync.ItemKind.SHIP, "member-9", -1, 0f, "blob"));

        assertEquals("blob", sync.item("jangala", OPEN, CoopMarketSync.ItemKind.SHIP, "member-9").detail(),
                "the host must shelve the hull the player actually sold, not a pristine reroll");
    }

    @Test
    void hireDiffReportsOnlyThePeopleThatVanished() {
        Map<String, CoopMarketSync.ItemKind> applied = new LinkedHashMap<>();
        applied.put("officer-1", CoopMarketSync.ItemKind.OFFICER);
        applied.put("merc-2", CoopMarketSync.ItemKind.MERC);
        applied.put("admin-3", CoopMarketSync.ItemKind.ADMIN);

        CoopMarketSync.HireDiff diff = CoopMarketSync.diffHires(applied, Set.of("officer-1"));

        assertEquals(Set.of("merc-2", "admin-3"), diff.hired().keySet());
        assertEquals(CoopMarketSync.ItemKind.ADMIN, diff.hired().get("admin-3"),
                "the claim has to say which pool the host should remove from");
        assertEquals(Set.of("officer-1"), diff.remaining().keySet());
    }

    @Test
    void hireDiffIgnoresPeopleTheLocalClientRolledItself() {
        Map<String, CoopMarketSync.ItemKind> applied = new LinkedHashMap<>();
        applied.put("officer-1", CoopMarketSync.ItemKind.OFFICER);

        CoopMarketSync.HireDiff diff = CoopMarketSync.diffHires(applied,
                Set.of("officer-1", "locally-rolled-9"));

        assertEquals(Set.of(), diff.hired().keySet());
        assertEquals(Set.of("officer-1"), diff.remaining().keySet());
    }

    @Test
    void anEmptyBaselineClaimsNothing() {
        assertEquals(Set.of(), CoopMarketSync.diffHires(Map.of(), Set.of()).hired().keySet());
        assertEquals(Set.of(), CoopMarketSync.diffHires(null, Set.of("a")).hired().keySet());
    }

    // ---- Phase 32: two submarkets at one market are two inventories ------------------------------

    @Test
    void twoSubmarketsAtOneMarketDoNotBleedIntoEachOther() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(commodity("supplies", 500)));
        sync.applySnapshot("jangala", STORAGE, List.of(commodity("supplies", 12),
                new CoopMarketSync.StockItem(CoopMarketSync.ItemKind.SHIP, "member-9", 1, 0f, "blob")));

        assertEquals(1, sync.contents("jangala", OPEN).size());
        assertEquals(2, sync.contents("jangala", STORAGE).size());
        assertEquals(500, sync.item("jangala", OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies").quantity(),
                "the shop's shelf is not the locker's");
        assertEquals(12, sync.item("jangala", STORAGE, CoopMarketSync.ItemKind.COMMODITY, "supplies").quantity());
        assertNull(sync.item("jangala", OPEN, CoopMarketSync.ItemKind.SHIP, "member-9"),
                "a parked hull must not appear on the shop's shelf");
    }

    @Test
    void replacingOneSubmarketLeavesTheOthersAlone() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", STORAGE, List.of(commodity("supplies", 400)));
        sync.applySnapshot("jangala", OPEN, List.of(commodity("fuel", 50)));

        // A second open-market snapshot is a full replacement of the open market and nothing else.
        sync.applySnapshot("jangala", OPEN, List.of());

        assertEquals(0, sync.contents("jangala", OPEN).size());
        assertEquals(400, sync.item("jangala", STORAGE, CoopMarketSync.ItemKind.COMMODITY, "supplies").quantity(),
                "the player's parked cargo must survive a shop reroll");
    }

    @Test
    void aTransactionOnlyMovesItsOwnSubmarketsStock() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(commodity("supplies", 500)));
        sync.applySnapshot("jangala", STORAGE, List.of(commodity("supplies", 400)));

        // A withdrawal from the locker: 50 leave storage, the shop is untouched.
        sync.applyTransaction(new CoopMarketSync.Transaction(
                "jangala", STORAGE, CoopMarketSync.ItemKind.COMMODITY, "supplies", 50, 0f));

        assertEquals(350, sync.item("jangala", STORAGE, CoopMarketSync.ItemKind.COMMODITY, "supplies").quantity());
        assertEquals(500, sync.item("jangala", OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies").quantity(),
                "this is the exact bug Phase 32 exists to fix: a locker move used to eat shop stock");
    }

    @Test
    void theSameMarketIdAtADifferentSubmarketIsADifferentShop() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(commodity("supplies", 500)));

        assertEquals(List.of(), sync.contents("jangala", Submarkets.SUBMARKET_BLACK));
        assertNull(sync.item("jangala", Submarkets.SUBMARKET_BLACK,
                CoopMarketSync.ItemKind.COMMODITY, "supplies"));
    }

    @Test
    void aTransactionWithoutASubmarketIsRejected() {
        // Fail loudly: a line with no submarket has no target, and picking one for it is how the
        // open market ended up absorbing storage moves in the first place.
        assertThrows(IllegalArgumentException.class, () -> new CoopMarketSync.Transaction(
                "jangala", "", CoopMarketSync.ItemKind.COMMODITY, "supplies", 1, 0f));
    }

    @Test
    void marketMessagesRoundTrip() {
        CoopMessages.Message snapshot = CoopMessages.marketSnapshot("s1", 1L, 10L, "jangala",
                STORAGE, 3, CoopMarketSync.encodeStock(List.of(commodity("supplies", 500))));
        CoopMessages.Message decodedSnap = CoopMessages.decode(CoopMessages.encode(snapshot));
        assertEquals(CoopMessages.Type.MARKET_SNAPSHOT, decodedSnap.type());
        assertEquals("jangala", CoopMessages.requiredPayloadString(decodedSnap, "marketId"));
        assertEquals(STORAGE, CoopMessages.requiredPayloadString(decodedSnap, "submarketId"));
        assertEquals(3L, CoopMessages.requiredPayloadLong(decodedSnap, "submarketCount"));
        assertEquals(500, CoopMarketSync.decodeStock(
                CoopMessages.requiredPayloadString(decodedSnap, "stock")).get(0).quantity());

        CoopMessages.Message open = CoopMessages.marketOpen("s1", 5L, 5L, "jangala",
                CoopMessages.SUBMARKET_ALL, "guest");
        CoopMessages.Message decodedOpen = CoopMessages.decode(CoopMessages.encode(open));
        assertEquals(CoopMessages.Type.MARKET_OPEN, decodedOpen.type());
        assertEquals("jangala", CoopMessages.requiredPayloadString(decodedOpen, "marketId"));
        assertEquals(CoopMessages.SUBMARKET_ALL,
                CoopMessages.requiredPayloadString(decodedOpen, "submarketId"));
        assertEquals("guest", CoopMessages.requiredPayloadString(decodedOpen, "playerId"));

        CoopMessages.Message txn = CoopMessages.marketTxn("s1", 2L, 20L, "jangala", STORAGE,
                "COMMODITY", "supplies", 120, 105.5f, "guest");
        CoopMessages.Message decodedTxn = CoopMessages.decode(CoopMessages.encode(txn));
        assertEquals(CoopMessages.Type.MARKET_TXN, decodedTxn.type());
        assertEquals(STORAGE, CoopMessages.requiredPayloadString(decodedTxn, "submarketId"));
        assertEquals("COMMODITY", CoopMessages.requiredPayloadString(decodedTxn, "kind"));
        assertEquals(120, CoopMessages.requiredPayloadLong(decodedTxn, "qty"));
        assertEquals(105.5f, CoopMessages.requiredPayloadFloat(decodedTxn, "unitPrice"));
        assertEquals("guest", CoopMessages.requiredPayloadString(decodedTxn, "actingPlayerId"));
        assertEquals("", CoopMessages.requiredPayloadString(decodedTxn, "detail"));
    }

    @Test
    void aMarketMessageWithoutASubmarketIdIsRejectedAtConstruction() {
        assertThrows(IllegalArgumentException.class,
                () -> CoopMessages.marketOpen("s1", 1L, 1L, "jangala", "", "guest"));
        assertThrows(NullPointerException.class,
                () -> CoopMessages.marketSnapshot("s1", 1L, 1L, "jangala", null, 1, ""));
        assertThrows(IllegalArgumentException.class,
                () -> CoopMessages.marketTxn("s1", 1L, 1L, "jangala", " ",
                        "COMMODITY", "supplies", 1, 0f, "guest"));
    }

    @Test
    void aSnapshotThatCountsNoSubmarketsIsRejected() {
        // submarketCount is what the guest's gate counts down; zero would release the shop before
        // anything had applied, and a negative one would never release it at all.
        assertThrows(IllegalArgumentException.class,
                () -> CoopMessages.marketSnapshot("s1", 1L, 1L, "jangala", OPEN, 0, ""));
    }

    @Test
    void aShipSellBackTxnCarriesTheDetailBlobThroughTheEnvelope() {
        String blob = new CoopShipDetail("member-4", "ISS Grudge", "hound_Standard", "hound_dhull",
                0.31f, 3, 2, List.of("dmod_engine"), List.of(), List.of(), List.of(), List.of(),
                Map.of("WS0001", "lightmg"), Map.of()).encode();

        CoopMessages.Message txn = CoopMessages.marketTxn("s1", 2L, 20L, "jangala", STORAGE,
                "SHIP", "member-4", -1, 0f, "guest", blob);
        CoopMessages.Message decoded = CoopMessages.decode(CoopMessages.encode(txn));

        assertEquals(blob, CoopMessages.requiredPayloadString(decoded, "detail"));
        assertEquals("hound_dhull",
                CoopShipDetail.decode(CoopMessages.requiredPayloadString(decoded, "detail")).hullSpecId());
    }

    // ---- R13: a transaction answers, and a refusal mutates nothing ---------------------------------

    private static CoopMarketSync.Transaction buy(String submarket, CoopMarketSync.ItemKind kind,
                                                  String itemId, int qty, float price) {
        return new CoopMarketSync.Transaction("jangala", submarket, kind, itemId, qty, price);
    }

    @Test
    void checkedBuyDecrementsTheShelfAndReportsWhatIsLeft() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(commodity("supplies", 500)));

        CoopMarketSync.TransactionResult result = sync.applyTransactionChecked(
                buy(OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies", 120, 100f));

        assertTrue(result.accepted());
        assertEquals(CoopMarketSync.Rejection.OK, result.reason());
        assertEquals(120, result.appliedQty(), "all-or-nothing: the applied qty is the requested one");
        assertEquals(380, result.remaining());
        assertEquals(100f, result.unitPrice(), "the price the shelf actually charges");
        assertEquals("", result.detail(), "an accepted line carries no diagnostic");
        assertEquals(380, sync.item("jangala", OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies").quantity());
    }

    @Test
    void aBuyBeyondTheShelfIsRefusedWholeRatherThanTrimmed() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(commodity("supplies", 120)));

        CoopMarketSync.TransactionResult result = sync.applyTransactionChecked(
                buy(OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies", 500, 100f));

        assertFalse(result.accepted());
        assertEquals(CoopMarketSync.Rejection.INSUFFICIENT_STOCK, result.reason());
        assertEquals(0, result.appliedQty(), "a partial fill would leave the client nothing to roll back");
        assertEquals(120, result.remaining(), "the shelf's untouched count");
        assertEquals(120, sync.item("jangala", OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies").quantity(),
                "a refused purchase must not touch the shelf");
    }

    @Test
    void aRefusalLeavesTheShopExactlyAsItWas() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(commodity("supplies", 120), commodity("fuel", 9),
                new CoopMarketSync.StockItem(CoopMarketSync.ItemKind.SHIP, "member-1", 1, 0f, "blob")));
        String before = CoopMarketSync.encodeStock(sync.contents("jangala", OPEN));

        sync.applyTransactionChecked(buy(OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies", 500, 100f));
        sync.applyTransactionChecked(buy(OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies", 0, 100f));
        sync.applyTransactionChecked(buy(OPEN, CoopMarketSync.ItemKind.SHIP, "member-1", 2, 0f));
        sync.applyTransactionChecked(buy(OPEN, CoopMarketSync.ItemKind.SHIP, "member-1", -2, 0f));

        assertEquals(before, CoopMarketSync.encodeStock(sync.contents("jangala", OPEN)),
                "the whole shop, in wire order, has to be identical after every refusal");
    }

    @Test
    void aBuyOfSomethingTheShelfDoesNotHaveIsRefusedAndInventsNoShop() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(commodity("supplies", 500)));

        CoopMarketSync.TransactionResult result = sync.applyTransactionChecked(
                buy(OPEN, CoopMarketSync.ItemKind.COMMODITY, "hand_weapons", 5, 100f));

        assertEquals(CoopMarketSync.Rejection.UNKNOWN_ITEM, result.reason());
        assertFalse(result.accepted());
        assertEquals(1, sync.contents("jangala", OPEN).size(), "no phantom listing appeared");
        assertEquals(List.of(), sync.contents("jangala", "never_opened"),
                "a buy must not materialize a shop either");
    }

    @Test
    void aZeroQuantityTransactionIsRefused() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(commodity("supplies", 500)));

        CoopMarketSync.TransactionResult result = sync.applyTransactionChecked(
                buy(OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies", 0, 100f));

        assertEquals(CoopMarketSync.Rejection.BAD_QUANTITY, result.reason());
        assertEquals(500, sync.item("jangala", OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies").quantity());
    }

    @Test
    void twoPlayersCannotBothBuyTheLastUnit() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(commodity("supplies", 1)));

        CoopMarketSync.TransactionResult first = sync.applyTransactionChecked(
                buy(OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies", 1, 100f));
        CoopMarketSync.TransactionResult second = sync.applyTransactionChecked(
                buy(OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies", 1, 100f));

        assertTrue(first.accepted());
        assertEquals(0, first.remaining());
        assertFalse(second.accepted(), "this is the R13 defect: both buyers used to be told yes");
        assertEquals(CoopMarketSync.Rejection.UNKNOWN_ITEM, second.reason(),
                "the listing is gone once its last unit sells");
        assertNull(sync.item("jangala", OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies"));
    }

    @Test
    void uniqueListingsAreBoughtAndSoldOneAtATime() {
        for (CoopMarketSync.ItemKind kind : List.of(CoopMarketSync.ItemKind.SHIP,
                CoopMarketSync.ItemKind.OFFICER, CoopMarketSync.ItemKind.MERC,
                CoopMarketSync.ItemKind.ADMIN)) {
            CoopMarketSync sync = new CoopMarketSync();
            sync.applySnapshot("jangala", OPEN, List.of(new CoopMarketSync.StockItem(kind, "u-1", 1, 0f)));

            assertEquals(CoopMarketSync.Rejection.BAD_QUANTITY,
                    sync.applyTransactionChecked(buy(OPEN, kind, "u-1", 2, 0f)).reason(),
                    kind + " cannot be bought in bulk");
            assertEquals(CoopMarketSync.Rejection.BAD_QUANTITY,
                    sync.applyTransactionChecked(buy(OPEN, kind, "u-1", -2, 0f)).reason(),
                    kind + " cannot be sold in bulk");

            CoopMarketSync.TransactionResult bought = sync.applyTransactionChecked(buy(OPEN, kind, "u-1", 1, 0f));
            assertTrue(bought.accepted(), kind + " is buyable one at a time");
            assertEquals(0, bought.remaining());
            assertNull(sync.item("jangala", OPEN, kind, "u-1"));

            CoopMarketSync.TransactionResult again = sync.applyTransactionChecked(buy(OPEN, kind, "u-1", 1, 0f));
            assertFalse(again.accepted(), "a hired " + kind + " cannot be hired twice");
            assertEquals(CoopMarketSync.Rejection.UNKNOWN_ITEM, again.reason(),
                    "the second buyer's answer has to be the same one an empty shelf gives");
        }
    }

    @Test
    void aSellOfSomethingUnlistedPutsItOnTheShelf() {
        // Explicit R13 decision: a sell is additive and carries its own price and detail, so it may
        // create a listing -- including a shop the host has not snapshotted yet (a locker deposit).
        CoopMarketSync sync = new CoopMarketSync();

        CoopMarketSync.TransactionResult result = sync.applyTransactionChecked(new CoopMarketSync.Transaction(
                "jangala", STORAGE, CoopMarketSync.ItemKind.COMMODITY, "supplies", -50, 77f));

        assertTrue(result.accepted(), "a sell of ours returning goods is not an error");
        assertEquals(-50, result.appliedQty());
        assertEquals(50, result.remaining());
        assertEquals(77f, result.unitPrice(), "nothing was listed, so the seller's price is the shelf's");
        assertEquals(50, sync.item("jangala", STORAGE, CoopMarketSync.ItemKind.COMMODITY, "supplies").quantity());
    }

    @Test
    void aSellAddsToAnExistingListingAndKeepsTheShelfsPrice() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(commodity("supplies", 100)));

        CoopMarketSync.TransactionResult result = sync.applyTransactionChecked(
                buy(OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies", -5, 999f));

        assertTrue(result.accepted());
        assertEquals(105, result.remaining());
        assertEquals(100f, result.unitPrice(), "a seller cannot reprice a listing that already exists");
        assertEquals(105, sync.item("jangala", OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies").quantity());
    }

    @Test
    void aSecondCopyOfAUniqueListingCannotBeShelved() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(
                new CoopMarketSync.StockItem(CoopMarketSync.ItemKind.SHIP, "member-1", 1, 0f, "blob")));

        CoopMarketSync.TransactionResult result = sync.applyTransactionChecked(new CoopMarketSync.Transaction(
                "jangala", OPEN, CoopMarketSync.ItemKind.SHIP, "member-1", -1, 0f, "blob"));

        assertEquals(CoopMarketSync.Rejection.DUPLICATE_UNIQUE, result.reason(),
                "one hull cannot sit on the same shelf twice");
        assertEquals(1, sync.item("jangala", OPEN, CoopMarketSync.ItemKind.SHIP, "member-1").quantity());
    }

    @Test
    void aCheckedBuyReportsTheShelfPriceNotTheClaimedOne() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(commodity("supplies", 500)));

        CoopMarketSync.TransactionResult result = sync.applyTransactionChecked(
                buy(OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies", 1, 1f));

        assertEquals(100f, result.unitPrice(),
                "a client cannot buy at a price it made up; the shelf's snapshotted price applies");
    }

    @Test
    void theWrapperReturnsTheStockAndRefusesExactlyLikeTheCheckedCall() {
        CoopMarketSync sync = new CoopMarketSync();
        sync.applySnapshot("jangala", OPEN, List.of(commodity("supplies", 120)));

        List<CoopMarketSync.StockItem> afterRefusal = sync.applyTransaction(
                buy(OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies", 500, 100f));
        List<CoopMarketSync.StockItem> afterSale = sync.applyTransaction(
                buy(OPEN, CoopMarketSync.ItemKind.COMMODITY, "supplies", -20, 100f));

        assertEquals(1, afterRefusal.size());
        assertEquals(120, afterRefusal.get(0).quantity(), "the old signature still sees an untouched shelf");
        assertEquals(140, afterSale.get(0).quantity());
    }

    @Test
    void aResultCannotClaimAcceptanceAndARefusalReasonAtOnce() {
        assertThrows(IllegalArgumentException.class, () -> new CoopMarketSync.TransactionResult(
                false, 0, 0, 0f, CoopMarketSync.Rejection.OK, ""));
        assertThrows(IllegalArgumentException.class, () -> new CoopMarketSync.TransactionResult(
                true, 1, 0, 0f, CoopMarketSync.Rejection.INSUFFICIENT_STOCK, ""));
    }
}
