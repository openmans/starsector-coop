package coop.campaign;

import com.fs.starfarer.api.FactoryAPI;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI.CoreUITradeMode;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.PlayerMarketTransaction;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.econ.EconomyAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.impl.campaign.ids.Submarkets;
import com.fs.starfarer.api.util.MutableValue;
import coop.net.CoopConnectionRole;
import coop.net.CoopMessages;
import coop.testing.LogCapture;
import coop.testing.ProxyDefaults;
import coop.testing.RecordingNetService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static coop.testing.TestSessions.activeGuestSession;
import static coop.testing.TestSessions.activeHostSession;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R13: {@code MARKET_TXN} in, {@code MARKET_TXN_RESULT} out, rollback on refusal.
 *
 * <p>The market screen no longer pauses the world, so the guest's engine has already charged the
 * player and handed over the goods by the time the host rules on the line. These tests pin both
 * halves of the contract: the authority answers every correlated line (and tallies only what it
 * accepted), and the guest undoes exactly its own purchase when the answer is "no" — once, however
 * many copies of the verdict arrive.
 */
class CoopCampaignReplicatorMarketTxnResultTest {

    private final LogCapture appender = new LogCapture();

    @AfterEach
    void detachAppenderAndSector() {
        appender.detach();
        Global.setSector(null);
        Global.setFactory(null);
    }

    // ---- wire body --------------------------------------------------------------------------------

    /**
     * The body is one delimited record in the documented field order, and it round-trips - including
     * a diagnostic that carries the delimiter.
     */
    @Test
    void theVerdictBodyRoundTripsAndKeepsItsFieldOrder() {
        CoopMarketSync.TransactionResult result = new CoopMarketSync.TransactionResult(
                false, 0, 12, 4.5f, CoopMarketSync.Rejection.INSUFFICIENT_STOCK,
                "on shelf=12 requested=50 | strict");
        CoopMarketTxnResult verdict = CoopMarketTxnResult.of("guest-player#7", result);

        CoopMarketTxnResult decoded = CoopMarketTxnResult.decode(verdict.encode());

        assertEquals(verdict, decoded, "the verdict must survive its own encoding");
        assertEquals("guest-player#7", decoded.txnId());
        assertEquals(12, decoded.remaining());
        assertEquals(4.5f, decoded.unitPrice());
        assertTrue(verdict.encode().contains("|false|0|12|4.5|INSUFFICIENT_STOCK|"),
                "field order is the wire contract: " + verdict.encode());
        assertTrue(decoded.detail().contains("| strict"),
                "an escaped delimiter must come back verbatim: " + decoded.detail());
    }

    /** An accepted verdict encodes the accepting reason, so the body reads without a second decoder. */
    @Test
    void anAcceptedVerdictNamesOkAsItsReason() {
        CoopMarketTxnResult verdict = CoopMarketTxnResult.decode(
                CoopMarketTxnResult.of("guest-player#9",
                        new CoopMarketSync.TransactionResult(true, 50, 150, 2f,
                                CoopMarketSync.Rejection.OK, "")).encode());

        assertTrue(verdict.accepted());
        assertEquals(CoopMarketSync.Rejection.OK, verdict.reason());
        assertEquals(50, verdict.appliedQty());
        assertEquals(150, verdict.remaining());
        assertEquals("guest-player#9", verdict.txnId());
    }

    /**
     * Wire compatibility: a {@code MARKET_TXN} body from a pre-R13 peer has no {@code txnId} and must
     * still parse, and the new factory with no id must produce exactly that body.
     */
    @Test
    void aTransactionWithoutATxnIdReadsAsNoCorrelation() {
        CoopMessages.Message legacy = new CoopMessages.Message(CoopMessages.Type.MARKET_TXN,
                "session-a", 7L, 5000L,
                "{\"marketId\":\"sindria\",\"submarketId\":\"open_market\",\"kind\":\"COMMODITY\","
                        + "\"itemId\":\"fuel\",\"qty\":50,\"unitPrice\":\"0.0\","
                        + "\"actingPlayerId\":\"guest-player\",\"detail\":\"\"}");
        CoopMessages.Message unCorrelated = CoopMessages.marketTxn("session-a", 7L, 5000L, "sindria",
                Submarkets.SUBMARKET_OPEN, "COMMODITY", "fuel", 50, 0f, "guest-player");

        assertEquals(CoopMessages.TXN_ID_NONE,
                CoopMessages.payload(legacy).optionalString("txnId", CoopMessages.TXN_ID_NONE),
                "an old body must read as \"no correlation\" rather than fail");
        assertEquals(CoopMessages.TXN_ID_NONE,
                CoopMessages.payload(unCorrelated).optionalString("txnId", CoopMessages.TXN_ID_NONE),
                "the pre-R13 factory still produces a body with no id at all");
        assertEquals(legacy.payloadJson(), unCorrelated.payloadJson(),
                "a sender that asks for no correlation must put the pre-R13 bytes on the wire");
        assertEquals("fuel", CoopMessages.payload(legacy).requiredString("itemId"));
    }

    /** The id travels as the trailing field, so an old reader that ignores unknown keys is unharmed. */
    @Test
    void theTxnIdIsTheTrailingFieldOfTheTransaction() {
        CoopMessages.Message line = CoopMessages.marketTxn("session-a", 7L, 5000L, "sindria",
                Submarkets.SUBMARKET_OPEN, "COMMODITY", "fuel", 50, 0f, "guest-player", "",
                "guest-player#7");

        assertEquals("guest-player#7", CoopMessages.requiredPayloadString(line, "txnId"));
        assertTrue(line.payloadJson().endsWith("\"txnId\":\"guest-player#7\"}"),
                "trailing on purpose: " + line.payloadJson());
        assertEquals("", CoopMessages.requiredPayloadString(line, "detail"),
                "and the pre-existing fields keep their order and meaning");
    }

    // ---- host: it answers, and only accepted lines are trades -------------------------------------

    @Test
    void theHostAnswersAnAcceptedLineWithTheSameTxnIdAndTheResultingStock() {
        List<String> ops = new ArrayList<>();
        Global.setSector(sectorWithOpenMarketCargo(recordingCargo(ops)));
        attachAppender();
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopCampaignReplicator replicator = hostReplicator(service);
        replicator.marketSync().applySnapshot("sindria", Submarkets.SUBMARKET_OPEN,
                List.of(new CoopMarketSync.StockItem(CoopMarketSync.ItemKind.COMMODITY, "fuel",
                        100, 2f)));

        replicator.handle(CoopMessages.marketTxn("session-a", 7L, 5000L, "sindria",
                Submarkets.SUBMARKET_OPEN, "COMMODITY", "fuel", 50, 0f, "guest-player", "",
                "guest-player#7"));

        CoopMarketTxnResult verdict = onlyVerdict(service);
        assertEquals("guest-player#7", verdict.txnId(), "the guest matches its journal by this id");
        assertTrue(verdict.accepted(), "the shelf held 100 and 50 was asked for: " + verdict);
        assertEquals(50, verdict.appliedQty());
        assertEquals(50, verdict.remaining(), "the verdict carries the stock the host has left");
        assertEquals(2f, verdict.unitPrice(), "and the price its own shelf applies");
        assertEquals(List.of("remove:fuel:50.0"), ops, "and the canonical shelf actually moved");
    }

    @Test
    void theHostRefusesMoreThanTheShelfHoldsAndSaysWhy() {
        List<String> ops = new ArrayList<>();
        Global.setSector(sectorWithOpenMarketCargo(recordingCargo(ops)));
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopCampaignReplicator replicator = hostReplicator(service);
        replicator.marketSync().applySnapshot("sindria", Submarkets.SUBMARKET_OPEN,
                List.of(new CoopMarketSync.StockItem(CoopMarketSync.ItemKind.COMMODITY, "fuel",
                        10, 2f)));

        replicator.handle(CoopMessages.marketTxn("session-a", 7L, 5000L, "sindria",
                Submarkets.SUBMARKET_OPEN, "COMMODITY", "fuel", 50, 0f, "guest-player", "",
                "guest-player#7"));

        CoopMarketTxnResult verdict = onlyVerdict(service);
        assertFalse(verdict.accepted(), "only 10 were left, 50 were asked for: " + verdict);
        assertEquals(CoopMarketSync.Rejection.INSUFFICIENT_STOCK, verdict.reason());
        assertEquals(0, verdict.appliedQty());
        assertEquals(10, verdict.remaining(), "the refusal says what is actually left");
        assertTrue(ops.isEmpty(), "and nothing was taken off the shelf: " + ops);
    }

    /** The R13 stat rule: a refused line is not a trade and must not enter the player's history. */
    @Test
    void aRefusedLineIsNotTalliedAsATrade() {
        Global.setSector(sectorWithOpenMarketCargo(recordingCargo(new ArrayList<>())));
        AtomicInteger trades = new AtomicInteger();
        CoopCampaignReplicator replicator = hostReplicator(
                new RecordingNetService(CoopConnectionRole.HOST));
        replicator.setStatsSink(countingTrades(trades));
        replicator.marketSync().applySnapshot("sindria", Submarkets.SUBMARKET_OPEN,
                List.of(new CoopMarketSync.StockItem(CoopMarketSync.ItemKind.COMMODITY, "fuel",
                        10, 2f)));

        replicator.handle(CoopMessages.marketTxn("session-a", 7L, 5000L, "sindria",
                Submarkets.SUBMARKET_OPEN, "COMMODITY", "fuel", 50, 0f, "guest-player", "",
                "guest-player#7"));

        assertEquals(0, trades.get(),
                "a line the authority refused never reached the player's trade history");
    }

    @Test
    void anAcceptedLineIsStillTalliedExactlyOnce() {
        Global.setSector(sectorWithOpenMarketCargo(recordingCargo(new ArrayList<>())));
        AtomicInteger trades = new AtomicInteger();
        CoopCampaignReplicator replicator = hostReplicator(
                new RecordingNetService(CoopConnectionRole.HOST));
        replicator.setStatsSink(countingTrades(trades));
        replicator.marketSync().applySnapshot("sindria", Submarkets.SUBMARKET_OPEN,
                List.of(new CoopMarketSync.StockItem(CoopMarketSync.ItemKind.COMMODITY, "fuel",
                        100, 2f)));

        replicator.handle(CoopMessages.marketTxn("session-a", 7L, 5000L, "sindria",
                Submarkets.SUBMARKET_OPEN, "COMMODITY", "fuel", 50, 0f, "guest-player", "",
                "guest-player#7"));

        assertEquals(1, trades.get(), "the refusal rule must not swallow real trades");
    }

    /**
     * Wire compatibility, the other direction: a line from a peer that predates R13 carries no id and
     * asks for no verdict, so the host must not put one on the wire (the old peer counts an unknown
     * type as an invalid frame).
     */
    @Test
    void aLineWithoutATxnIdIsAnsweredWithNothing() {
        Global.setSector(sectorWithOpenMarketCargo(recordingCargo(new ArrayList<>())));
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopCampaignReplicator replicator = hostReplicator(service);
        replicator.marketSync().applySnapshot("sindria", Submarkets.SUBMARKET_OPEN,
                List.of(new CoopMarketSync.StockItem(CoopMarketSync.ItemKind.COMMODITY, "fuel",
                        100, 2f)));

        replicator.handle(CoopMessages.marketTxn("session-a", 7L, 5000L, "sindria",
                Submarkets.SUBMARKET_OPEN, "COMMODITY", "fuel", 50, 0f, "guest-player"));

        assertTrue(verdicts(service).isEmpty(),
                "there is nothing to correlate, so there is no verdict: " + service.sent);
    }

    // ---- guest: rollback --------------------------------------------------------------------------

    @Test
    void theGuestRollsBackARefusedPurchaseOnceAndRefundsTheCredits() {
        List<String> ops = new ArrayList<>();
        MutableValue credits = new MutableValue(5000f);
        Global.setSector(sectorWithPlayerFleet(recordingCargo(ops, credits), new ArrayList<>()));
        attachAppender();
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.GUEST);
        CoopCampaignReplicator replicator = guestReplicator(service);

        replicator.onPlayerMarketTransaction(
                transaction("sindria", Submarkets.SUBMARKET_OPEN, commodityStack("fuel", 50)));
        String txnId = CoopMessages.requiredPayloadString(onlyTxn(service), "txnId");
        assertTrue(txnId.startsWith("guest-player#"),
                "the id is the sender plus the line's own seq: " + txnId);
        assertTrue(credits.get() == 5000f, "the engine already charged the player before the verdict");

        replicator.handle(verdictMessage(txnId, refused(CoopMarketSync.Rejection.INSUFFICIENT_STOCK)));

        assertEquals(List.of("remove:fuel:50.0"), ops,
                "the goods the player never owned go back to the shelf");
        assertEquals(6000f, credits.get(), 0.001f,
                "and the 1000 credits the trade cost are returned (the line was priced 1000/50)");
        assertTrue(appender.messages().stream().anyMatch(m -> m.contains("rolled back")),
                "the refusal is named in the log: " + appender.messages());
    }

    /** A second copy of the same verdict must not move anything a second time. */
    @Test
    void aRepeatedVerdictIsIdempotent() {
        List<String> ops = new ArrayList<>();
        MutableValue credits = new MutableValue(5000f);
        Global.setSector(sectorWithPlayerFleet(recordingCargo(ops, credits), new ArrayList<>()));
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.GUEST);
        CoopCampaignReplicator replicator = guestReplicator(service);
        replicator.onPlayerMarketTransaction(
                transaction("sindria", Submarkets.SUBMARKET_OPEN, commodityStack("fuel", 50)));
        CoopMessages.Message verdict = verdictMessage(
                CoopMessages.requiredPayloadString(onlyTxn(service), "txnId"),
                refused(CoopMarketSync.Rejection.UNKNOWN_ITEM));

        replicator.handle(verdict);
        List<String> afterFirst = new ArrayList<>(ops);
        float creditsAfterFirst = credits.get();
        replicator.handle(verdict);

        assertEquals(afterFirst, ops, "a replay must not take the goods twice");
        assertEquals(creditsAfterFirst, credits.get(), 0.001f, "nor refund twice");
    }

    /** A verdict for a line this engine never journalled is noisy in the log, never a crash. */
    @Test
    void aVerdictForAnUnknownTransactionIsLoggedAndIgnored() {
        attachAppender();
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.GUEST);
        CoopCampaignReplicator replicator = guestReplicator(service);

        replicator.handle(verdictMessage("someone-else#3",
                refused(CoopMarketSync.Rejection.UNKNOWN_ITEM)));

        assertTrue(appender.messages().stream().anyMatch(m -> m.contains("not waiting on")),
                "the unknown id is logged: " + appender.messages());
        assertTrue(service.sent.isEmpty(), "and nothing is sent in reply: " + service.sent);
    }

    @Test
    void aMalformedVerdictIsDroppedWithAWarning() {
        attachAppender();
        CoopCampaignReplicator replicator = guestReplicator(
                new RecordingNetService(CoopConnectionRole.GUEST));

        replicator.handle(CoopMessages.marketTxnResult("session-a", 9L, 6000L, "not-a-verdict"));

        assertTrue(appender.messages().stream().anyMatch(m -> m.contains("unreadable")),
                "an unparseable body is named, not guessed at: " + appender.messages());
    }

    /** An accepted verdict keeps the purchase and takes the authority's own price and remainder. */
    @Test
    void anAcceptedVerdictKeepsThePurchaseAndCorrectsTheLocalStock() {
        Global.setSector(sectorWithOpenMarketCargo(recordingCargo(new ArrayList<>())));
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.GUEST);
        CoopCampaignReplicator replicator = guestReplicator(service);
        replicator.marketSync().applySnapshot("sindria", Submarkets.SUBMARKET_OPEN,
                List.of(new CoopMarketSync.StockItem(CoopMarketSync.ItemKind.COMMODITY, "fuel",
                        100, 2f)));
        replicator.onPlayerMarketTransaction(
                transaction("sindria", Submarkets.SUBMARKET_OPEN, commodityStack("fuel", 50)));
        String txnId = CoopMessages.requiredPayloadString(onlyTxn(service), "txnId");

        replicator.handle(verdictMessage(txnId, new CoopMarketSync.TransactionResult(
                true, 50, 41, 3f, CoopMarketSync.Rejection.OK, "")));

        CoopMarketSync.StockItem fuel = replicator.marketSync().item("sindria",
                Submarkets.SUBMARKET_OPEN, CoopMarketSync.ItemKind.COMMODITY, "fuel");
        assertNotNull(fuel, "an accepted purchase leaves the listing in place");
        assertEquals(41, fuel.quantity(),
                "the authority's remainder wins: a second trader may have taken one in the same tick");
        assertEquals(3f, fuel.unitPrice(), 0.001f, "and so does its price");
    }

    // ---- gate -------------------------------------------------------------------------------------

    /**
     * R13: a verdict releases the snapshot gate. Otherwise a dock whose transaction raced the
     * snapshot pays the full 5 s timeout with the trade options greyed out, every time.
     */
    @Test
    void aVerdictReleasesTheSnapshotGate() {
        List<String> ops = new ArrayList<>();
        MutableValue credits = new MutableValue(5000f);
        Global.setSector(sectorWithPlayerFleet(recordingCargo(ops, credits), new ArrayList<>()));
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.GUEST);
        CoopCampaignReplicator replicator = guestReplicator(service);
        replicator.onPlayerMarketTransaction(
                transaction("sindria", Submarkets.SUBMARKET_OPEN, commodityStack("fuel", 50)));
        replicator.marketSyncGate().onOpenRequested("sindria", 1000L);
        assertTrue(replicator.marketSyncGate().isBlocking(1500L), "the gate starts armed");

        replicator.handle(verdictMessage(
                CoopMessages.requiredPayloadString(onlyTxn(service), "txnId"),
                refused(CoopMarketSync.Rejection.INSUFFICIENT_STOCK)));

        assertNull(replicator.marketSyncGate().pendingMarketId(),
                "the host answered for this market, so the shop opens on the verdict");
        assertFalse(replicator.marketSyncGate().isBlocking(1501L));
    }

    // ---- harness ----------------------------------------------------------------------------------

    private void attachAppender() {
        appender.attachTo(coop.util.CoopLog.getLogger(CoopCampaignReplicator.class));
    }

    private static CoopCampaignReplicator hostReplicator(RecordingNetService service) {
        return new CoopCampaignReplicator(service, activeHostSession(), () -> 5678L);
    }

    private static CoopCampaignReplicator guestReplicator(RecordingNetService service) {
        return new CoopCampaignReplicator(service, activeGuestSession(), () -> 5678L);
    }

    private static List<CoopMessages.Message> verdicts(RecordingNetService service) {
        return service.sent.stream()
                .filter(m -> m.type() == CoopMessages.Type.MARKET_TXN_RESULT)
                .toList();
    }

    private static CoopMarketTxnResult onlyVerdict(RecordingNetService service) {
        List<CoopMessages.Message> sent = verdicts(service);
        assertEquals(1, sent.size(), "exactly one verdict per line: " + service.sent);
        return CoopMarketTxnResult.decode(CoopMessages.requiredPayloadString(sent.get(0), "result"));
    }

    private static CoopMessages.Message onlyTxn(RecordingNetService service) {
        List<CoopMessages.Message> sent = service.sent.stream()
                .filter(m -> m.type() == CoopMessages.Type.MARKET_TXN)
                .toList();
        assertEquals(1, sent.size(), "one confirmed transaction is one line: " + service.sent);
        return sent.get(0);
    }

    private static CoopMessages.Message verdictMessage(String txnId,
                                                       CoopMarketSync.TransactionResult result) {
        return CoopMessages.marketTxnResult("session-a", 9L, 6000L,
                CoopMarketTxnResult.of(txnId, result).encode());
    }

    private static CoopMarketSync.TransactionResult refused(CoopMarketSync.Rejection reason) {
        return new CoopMarketSync.TransactionResult(false, 0, 0, 0f, reason, "refused in a test");
    }

    private static CoopCampaignReplicator.StatsSink countingTrades(AtomicInteger trades) {
        return new CoopCampaignReplicator.StatsSink() {
            @Override
            public void onTrade(String playerId, String marketId, long netCredits) {
                trades.incrementAndGet();
            }

            @Override
            public void onMissionClaimed(String playerId) {
            }

            @Override
            public void onSalvageConsumed() {
            }

            @Override
            public void onColonyFounded(String playerId) {
            }
        };
    }

    /**
     * A CargoAPI that records the stack mutations, and can carry a credit balance when it stands in
     * for the player's own cargo.
     */
    private static CargoAPI recordingCargo(List<String> ops) {
        return recordingCargo(ops, null);
    }

    private static CargoAPI recordingCargo(List<String> ops, MutableValue credits) {
        Map<String, Answer> answers = new java.util.HashMap<>();
        answers.put("removeCommodity", args -> {
            ops.add("remove:" + args[0] + ":" + args[1]);
            return null;
        });
        answers.put("addCommodity", args -> {
            ops.add("add:" + args[0] + ":" + args[1]);
            return null;
        });
        if (credits != null) {
            answers.put("getCredits", args -> credits);
        }
        return fake(CargoAPI.class, answers);
    }

    /** Sector whose "sindria" market resolves, with a player fleet holding the given cargo. */
    private static SectorAPI sectorWithPlayerFleet(CargoAPI playerCargo, List<String> shipOps) {
        FleetDataAPI fleetData = fake(FleetDataAPI.class, Map.<String, Answer>of(
                "getMembersListCopy", args -> new ArrayList<>(),
                "addFleetMember", args -> {
                    shipOps.add("addShip");
                    return null;
                }));
        CampaignFleetAPI fleet = fake(CampaignFleetAPI.class, Map.<String, Answer>of(
                "getCargo", args -> playerCargo,
                "getFleetData", args -> fleetData));
        EconomyAPI economy = economyFor(marketWithOpenSubmarket(null));
        return fake(SectorAPI.class, Map.<String, Answer>of(
                "getPlayerFleet", args -> fleet,
                "getEconomy", args -> economy));
    }

    /** Sector whose "sindria" open submarket reports the given cargo (null = never materialized). */
    private static SectorAPI sectorWithOpenMarketCargo(Object cargo) {
        return fake(SectorAPI.class, Map.<String, Answer>of(
                "getEconomy", args -> economyFor(marketWithOpenSubmarket(cargo))));
    }

    private static MarketAPI marketWithOpenSubmarket(Object cargo) {
        SubmarketAPI submarket = fake(SubmarketAPI.class, Map.<String, Answer>of(
                "getCargoNullOk", args -> cargo,
                "getCargo", args -> cargo,
                "getSpecId", args -> Submarkets.SUBMARKET_OPEN));
        return fake(MarketAPI.class, Map.<String, Answer>of(
                "hasSubmarket", args -> Submarkets.SUBMARKET_OPEN.equals(args[0]),
                "getSubmarket", args -> Submarkets.SUBMARKET_OPEN.equals(args[0]) ? submarket : null,
                "getId", args -> "sindria"));
    }

    private static EconomyAPI economyFor(MarketAPI market) {
        return fake(EconomyAPI.class, Map.<String, Answer>of("getMarket", args -> market));
    }

    private static PlayerMarketTransaction transaction(String marketId, String submarketSpecId,
                                                       CargoStackAPI bought) {
        Global.setFactory(fake(FactoryAPI.class, Map.of()));
        SubmarketAPI submarket = submarketSpecId == null ? null
                : fake(SubmarketAPI.class, Map.<String, Answer>of("getSpecId", args -> submarketSpecId));
        MarketAPI market = fake(MarketAPI.class, Map.<String, Answer>of("getId", args -> marketId));
        PlayerMarketTransaction transaction =
                new PlayerMarketTransaction(market, submarket, CoreUITradeMode.OPEN);
        transaction.setBought(fake(CargoAPI.class, Map.<String, Answer>of(
                "getStacksCopy", args -> new ArrayList<>(List.of(bought)))));
        // The player paid 1000 credits for the 50 units: one credit figure per transaction, spread
        // over the units, which is what the rollback refund is sized from.
        transaction.setCreditValue(-1000f);
        return transaction;
    }

    private static CargoStackAPI commodityStack(String commodityId, int size) {
        return fake(CargoStackAPI.class, Map.<String, Answer>of(
                "isCommodityStack", args -> true,
                "getCommodityId", args -> commodityId,
                "getSize", args -> (float) size));
    }

    private interface Answer {
        Object answer(Object[] args);
    }

    @SuppressWarnings("unchecked")
    private static <T> T fake(Class<T> type, Map<String, Answer> answers) {
        return (T) Proxy.newProxyInstance(
                type.getClassLoader(),
                new Class<?>[]{type},
                (proxy, method, args) -> {
                    Object[] safeArgs = args == null ? new Object[0] : args;
                    switch (method.getName()) {
                        case "toString":
                            return "Fake" + type.getSimpleName();
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == safeArgs[0];
                        default:
                            break;
                    }
                    Answer answer = answers.get(method.getName());
                    return answer == null
                            ? ProxyDefaults.defaultValue(method.getReturnType())
                            : answer.answer(safeArgs);
                });
    }
}
