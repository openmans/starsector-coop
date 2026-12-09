package coop.campaign;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import coop.util.CoopLog;

import static coop.util.CoopText.requireText;

/**
 * Host-authoritative market contents and transaction effects (Phase 12).
 *
 * <p>The submarket ship/weapon/fighter/commodity stock and the hireable officer/mercenary pool at a
 * market are host-owned. When either player opens a market the host snapshots its contents
 * ({@code MARKET_SNAPSHOT}) and the guest renders that snapshot ({@link #applySnapshot}) instead of
 * generating its own, closing the "host and guest see different shop/officer stock" divergence.
 *
 * <p><b>Phase 32:</b> stock is keyed by (market, submarket), not by market. The open market, the
 * black market, the military submarket and the player's storage locker are four separate
 * inventories that happen to share a {@code CargoAPI} shape, and one open produces one snapshot per
 * submarket the host has there.
 *
 * <p>Buy/sell/hire applies to the host's canonical market: the acting client sends a
 * {@code MARKET_TXN} ({@link Transaction}); the host applies it ({@link #applyTransactionChecked})
 * to the authoritative stock and re-broadcasts the resulting snapshot. Credits/cargo/ships/officers
 * land in the acting player's own per-player state (handled by the engine on that client) — this
 * model only tracks the shared stock/availability so both clients agree on what remains for sale.
 *
 * <p><b>R13.</b> The market screen no longer pauses the world, so two clients can trade against the
 * same shelf at once. {@link #applyTransactionChecked} therefore returns a
 * {@link TransactionResult} that says whether the line was accepted, how much moved and what is left
 * — a refused line changes nothing, so the client can undo the purchase it already made optimistically.
 * {@link #applyTransaction} remains as a stock-returning wrapper for the call sites that only wanted
 * the new contents, and logs each refusal.
 */
public final class CoopMarketSync {

    public enum ItemKind {
        COMMODITY,
        SHIP,
        WEAPON,
        FIGHTER,
        /**
         * A {@code SpecialItemData} stack: modspecs, blueprints, AI cores, nanoforges, and every other
         * item the engine models as {@code CargoItemType.SPECIAL}. The item id is not a plain spec id
         * — it is {@link #specialItemId(String, String)}, because a special is identified by
         * <em>both</em> its id and its (nullable) data payload, and {@code SpecialItemData.equals}
         * compares both. A modspec's data is the hullmod id it teaches; an AI core's is null.
         */
        SPECIAL,
        OFFICER,
        MERC,
        /**
         * A freelance administrator. Distinct from {@link #OFFICER} because the engine keeps admins in
         * a second pool with its own accessors ({@code addAvailableAdmin} / {@code getAdmin}), so the
         * apply side has to branch on it anyway — see {@link CoopPersonDetail}.
         */
        ADMIN
    }

    /**
     * A single stockable line item at a market.
     *
     * <p>{@code detail} is an opaque, kind-specific blob (empty for fungible stacks). SHIP listings
     * carry a {@link CoopShipDetail} — a hull's D-mods, s-mods, refit and CR are not recoverable from
     * a variant id, and a listing rebuilt from the id alone arrives pristine and mispriced.
     * OFFICER/MERC/ADMIN listings carry a {@link CoopPersonDetail}.
     *
     * <p>Because the detail reconstructs the real variant, {@link #unitPrice} stays 0 for ships and
     * the guest's own engine prices the listing — by construction it now prices the same hull with
     * the same mods and the same CR as the host's, so the two displayed prices agree without the
     * price ever riding the wire.
     */
    public record StockItem(ItemKind kind, String itemId, int quantity, float unitPrice, String detail) {
        public StockItem {
            kind = Objects.requireNonNull(kind, "kind");
            itemId = requireText(itemId, "itemId");
            if (quantity < 0) {
                throw new IllegalArgumentException("quantity must be >= 0");
            }
            detail = CoopDelimited.normalize(detail);
        }

        /** A fungible line with no kind-specific detail. */
        public StockItem(ItemKind kind, String itemId, int quantity, float unitPrice) {
            this(kind, itemId, quantity, unitPrice, "");
        }

        public String key() {
            return kind.name() + ":" + itemId;
        }

        public StockItem withQuantity(int newQuantity) {
            return new StockItem(kind, itemId, Math.max(0, newQuantity), unitPrice, detail);
        }
    }

    /**
     * Acting-client report of a buy/sell/hire against a market.
     *
     * <p>{@code detail} mirrors {@link StockItem#detail()}: a sell-back carries the full
     * {@link CoopShipDetail} of the hull being handed over, so the ship the host puts back on the
     * shelf is the battered one the player actually sold, not a pristine reroll of its base variant.
     */
    public record Transaction(String marketId, String submarketId, ItemKind kind, String itemId,
                              int qty, float unitPrice, String detail) {
        public Transaction {
            marketId = requireText(marketId, "marketId");
            submarketId = requireText(submarketId, "submarketId");
            kind = Objects.requireNonNull(kind, "kind");
            itemId = requireText(itemId, "itemId");
            detail = CoopDelimited.normalize(detail);
        }

        public Transaction(String marketId, String submarketId, ItemKind kind, String itemId, int qty,
                           float unitPrice) {
            this(marketId, submarketId, kind, itemId, qty, unitPrice, "");
        }
    }

    // ---- Transaction outcomes (R13) --------------------------------------------------------------

    /**
     * Why {@link #applyTransactionChecked} refused a transaction.
     *
     * <p>{@link #OK} is the accepting value rather than a null reason, so every result can be read
     * without a null check and a {@code TXN_RESULT} can carry the enum's name verbatim.
     */
    public enum Rejection {
        /** The whole transaction was applied. */
        OK,
        /**
         * A buy of a listing this shop does not have. Also the answer to the second buy of a unique
         * listing: the shelf stopped holding it when the first buyer took it, so there is nothing
         * left to sell twice.
         */
        UNKNOWN_ITEM,
        /**
         * A buy for more than the shelf holds. Refused whole, never trimmed — see
         * {@link TransactionResult} for why partial fills are not offered.
         */
        INSUFFICIENT_STOCK,
        /**
         * {@code qty == 0}, a unique listing in any quantity other than 1, or a sell large enough to
         * overflow the shelf's count.
         */
        BAD_QUANTITY,
        /**
         * A sell-back of a unique listing that is already on the shelf. One hull (or one person)
         * cannot be shelved twice; a second copy means a duplicated delivery, not a second item.
         */
        DUPLICATE_UNIQUE
    }

    /**
     * What {@link #applyTransactionChecked} did with a {@link Transaction}.
     *
     * <p><b>All or nothing.</b> {@code accepted} is true only when the entire {@code qty} moved, so
     * {@code appliedQty} is either the transaction's own signed quantity or {@code 0}. A partial fill
     * is deliberately not offered: the acting client has already handed the player the goods and
     * charged them (its optimistic purchase runs ahead of the host's answer, now that the market
     * screen no longer pauses the world), and a half-filled line gives it nothing clean to roll back
     * to. Refusing the whole line leaves exactly two outcomes the client can act on — keep the
     * purchase, or undo all of it.
     *
     * <p>{@code remaining} is the quantity left on the shelf after the transaction ({@code 0} when
     * the listing is gone, or when the shop never held it). {@code unitPrice} is the price the shelf
     * actually applies: the listing's snapshotted price for anything already listed, so a client
     * cannot talk up the price of what it is buying (or of what it is selling back) by claiming one.
     * {@code detail} is a short human diagnostic — empty on acceptance, and on a refusal the numbers
     * behind it, for the one-line log the caller writes.
     */
    public record TransactionResult(boolean accepted, int appliedQty, int remaining, float unitPrice,
                                    Rejection reason, String detail) {
        public TransactionResult {
            reason = Objects.requireNonNull(reason, "reason");
            if (accepted != (reason == Rejection.OK)) {
                throw new IllegalArgumentException(
                        "accepted=" + accepted + " contradicts reason=" + reason);
            }
            detail = detail == null ? "" : detail;
        }

        public boolean rejected() {
            return !accepted;
        }

        /** The result in one line, for a log or a {@code TXN_RESULT} payload. */
        public String describe() {
            return (accepted ? "accepted" : "rejected " + reason)
                    + " appliedQty=" + appliedQty
                    + " remaining=" + remaining
                    + " unitPrice=" + unitPrice
                    + (detail.isEmpty() ? "" : " (" + detail + ")");
        }
    }

    /** SHIP/OFFICER/MERC/ADMIN listings are one-of-a-kind: quantity is 0 or 1, never more. */
    public static boolean isUnique(ItemKind kind) {
        return kind == ItemKind.SHIP || kind == ItemKind.OFFICER
                || kind == ItemKind.MERC || kind == ItemKind.ADMIN;
    }

    // ---- SPECIAL item identity ------------------------------------------------------------------

    /**
     * Packs a {@code SpecialItemData}'s (id, data) pair into one stock item id.
     *
     * <p>Both halves are load-bearing: {@code SpecialItemData.equals} compares id <em>and</em> data,
     * and {@code CargoAPI.removeItems(SPECIAL, data, n)} matches by equality, so a modspec
     * reconstructed with a blank data instead of its hullmod id would be un-removable. {@code data} is
     * nullable in the engine (AI cores, nanoforges) and null is normalized to the empty string on the
     * wire; {@link #specialData(String)} maps it back to null.
     *
     * <p>Packed as a two-field {@link CoopDelimited} record so an id or data containing {@code |}
     * still round-trips (one nesting level inside the stock line's own field).
     */
    public static String specialItemId(String id, String data) {
        return CoopDelimited.field(requireText(id, "specialId"))
                + "|" + CoopDelimited.field(data == null ? "" : data);
    }

    public static String specialId(String itemId) {
        return CoopDelimited.split(Objects.requireNonNull(itemId, "itemId")).get(0);
    }

    /** The special's data payload, or null when it carries none (AI cores, nanoforges). */
    public static String specialData(String itemId) {
        List<String> fields = CoopDelimited.split(Objects.requireNonNull(itemId, "itemId"));
        String data = fields.size() < 2 ? "" : fields.get(1);
        return data.isEmpty() ? null : data;
    }

    /**
     * Phase 32: which shop at which market. One market carries up to four shared submarkets
     * ({@code open_market}, {@code black_market}, {@code generic_military}, {@code storage}), and
     * they are entirely separate inventories — a per-market key merged a player's storage locker
     * into the open market's shelf, which is the defect that phase exists to fix.
     */
    private record ShopKey(String marketId, String submarketId) {
        private ShopKey {
            marketId = requireText(marketId, "marketId");
            submarketId = requireText(submarketId, "submarketId");
        }
    }

    // (marketId, submarketId) -> (item key -> stock)
    private final Map<ShopKey, Map<String, StockItem>> stockByShop = new LinkedHashMap<>();

    /** Replace one submarket's stock with the host snapshot. Returns the stored items in order. */
    public synchronized List<StockItem> applySnapshot(String marketId, String submarketId,
                                                     List<StockItem> items) {
        Map<String, StockItem> stock = new LinkedHashMap<>();
        if (items != null) {
            for (StockItem item : items) {
                stock.put(item.key(), item);
            }
        }
        stockByShop.put(new ShopKey(marketId, submarketId), stock);
        return new ArrayList<>(stock.values());
    }

    public synchronized List<StockItem> contents(String marketId, String submarketId) {
        Map<String, StockItem> stock = stockByShop.get(new ShopKey(marketId, submarketId));
        return stock == null ? List.of() : new ArrayList<>(stock.values());
    }

    public synchronized StockItem item(String marketId, String submarketId, ItemKind kind, String itemId) {
        Map<String, StockItem> stock = stockByShop.get(new ShopKey(marketId, submarketId));
        return stock == null ? null : stock.get(kind.name() + ":" + requireText(itemId, "itemId"));
    }

    /**
     * Applies a transaction to the canonical stock and says what happened.
     *
     * <p>A buy/hire (positive {@code qty}) decrements the shared availability only if the shelf holds
     * the whole quantity; a sell (negative {@code qty}) increments it. SHIP/OFFICER/MERC/ADMIN lines
     * are unique — quantity drops to 0 on purchase, removing the listing, and a second buy of it is
     * refused as {@link Rejection#UNKNOWN_ITEM}.
     *
     * <p><b>A sell is additive and self-describing, so it may create a listing.</b> A player selling
     * something the market never listed (a hull, a stack from their own cargo, a deposit into the
     * shared locker) is putting goods <em>onto</em> the shelf, and the line carries everything that
     * listing needs. That is why an unknown item is accepted for a sell and refused for a buy: a buy
     * of nothing is not a trade, while a sell of something is the only way goods ever reach a shelf
     * the host has not snapshotted yet.
     *
     * <p>Nothing is mutated on a refusal — the shelf is byte-identical to what it was.
     */
    public synchronized TransactionResult applyTransactionChecked(Transaction txn) {
        Objects.requireNonNull(txn, "txn");
        ShopKey shopKey = new ShopKey(txn.marketId(), txn.submarketId());
        String key = txn.kind().name() + ":" + txn.itemId();
        boolean unique = isUnique(txn.kind());
        if (txn.qty() == 0) {
            return refusal(Rejection.BAD_QUANTITY, 0, 0f, "qty is zero");
        }
        Map<String, StockItem> stock = stockByShop.get(shopKey);
        StockItem existing = stock == null ? null : stock.get(key);
        if (txn.qty() > 0) {
            return applyBuy(txn, stock, existing, key, unique);
        }
        return applySell(txn, shopKey, existing, key, unique);
    }

    private TransactionResult applyBuy(Transaction txn, Map<String, StockItem> stock,
                                       StockItem existing, String key, boolean unique) {
        float shelfPrice = existing == null ? 0f : existing.unitPrice();
        int onShelf = existing == null ? 0 : existing.quantity();
        if (unique && txn.qty() != 1) {
            return refusal(Rejection.BAD_QUANTITY, onShelf, shelfPrice,
                    "a unique listing is bought one at a time, requested " + txn.qty());
        }
        if (existing == null) {
            return refusal(Rejection.UNKNOWN_ITEM, 0, 0f, "no such listing on the shelf");
        }
        if (existing.quantity() < txn.qty()) {
            // Strict: no partial fill. The client rolls its whole purchase back instead.
            return refusal(Rejection.INSUFFICIENT_STOCK, existing.quantity(), shelfPrice,
                    "on shelf=" + existing.quantity() + " requested=" + txn.qty());
        }
        int remaining = existing.quantity() - txn.qty();
        if (remaining == 0) {
            stock.remove(key);
        } else {
            stock.put(key, existing.withQuantity(remaining));
        }
        return new TransactionResult(true, txn.qty(), remaining, existing.unitPrice(),
                Rejection.OK, "");
    }

    private TransactionResult applySell(Transaction txn, ShopKey shopKey, StockItem existing,
                                        String key, boolean unique) {
        long delta = -(long) txn.qty();
        float shelfPrice = existing == null ? 0f : existing.unitPrice();
        int onShelf = existing == null ? 0 : existing.quantity();
        if (unique && txn.qty() != -1) {
            return refusal(Rejection.BAD_QUANTITY, onShelf, shelfPrice,
                    "a unique listing is sold one at a time, requested " + txn.qty());
        }
        if (unique && existing != null) {
            return refusal(Rejection.DUPLICATE_UNIQUE, existing.quantity(), shelfPrice,
                    "already shelved as " + existing.key());
        }
        long rawRemaining = (existing == null ? 0L : existing.quantity()) + delta;
        if (rawRemaining > Integer.MAX_VALUE) {
            return refusal(Rejection.BAD_QUANTITY, onShelf, shelfPrice,
                    "would overflow the shelf count");
        }
        int remaining = (int) rawRemaining;
        Map<String, StockItem> stock = stockByShop.computeIfAbsent(shopKey, k -> new LinkedHashMap<>());
        if (existing == null) {
            // A sell of something the market never listed brings its own detail and price with it.
            stock.put(key, new StockItem(txn.kind(), txn.itemId(), remaining, txn.unitPrice(),
                    txn.detail()));
        } else {
            // An existing listing keeps the detail and price it was snapshotted with.
            stock.put(key, existing.withQuantity(remaining));
        }
        return new TransactionResult(true, txn.qty(), remaining,
                existing == null ? txn.unitPrice() : existing.unitPrice(), Rejection.OK, "");
    }

    private static TransactionResult refusal(Rejection reason, int remaining, float unitPrice,
                                            String detail) {
        return new TransactionResult(false, 0, remaining, unitPrice, reason, detail);
    }

    /**
     * Applies a transaction and returns the resulting stock for that shop, as before.
     *
     * <p>Kept for the existing call sites, which only ever wanted the new stock. It routes through
     * {@link #applyTransactionChecked} so there is one implementation of the rules, and writes one
     * {@code CoopLog.warn} line naming the refused line — before R13 a refusal was indistinguishable
     * from a sale of zero units, and two players could both buy the last item without anyone
     * noticing. A caller that has to act on the outcome (the client rolling back its optimistic
     * purchase) calls {@link #applyTransactionChecked} instead.
     */
    public synchronized List<StockItem> applyTransaction(Transaction txn) {
        TransactionResult result = applyTransactionChecked(txn);
        if (result.rejected()) {
            CoopLog.warn(CoopMarketSync.class, "Coop MARKET_TXN refused market=" + txn.marketId()
                    + " submarket=" + txn.submarketId() + " item=" + txn.kind() + ":" + txn.itemId()
                    + " qty=" + txn.qty() + " reason=" + result.reason() + " " + result.describe());
        }
        Map<String, StockItem> stock = stockByShop.get(new ShopKey(txn.marketId(), txn.submarketId()));
        return stock == null ? List.of() : new ArrayList<>(stock.values());
    }

    public synchronized void clear() {
        stockByShop.clear();
    }

    /**
     * R13: correct one listing from the host's verdict on a transaction.
     *
     * <p>The guest applies its own purchase optimistically, so its copy of the shelf is a guess
     * until {@code MARKET_TXN_RESULT} lands. When the host accepted the line but priced it
     * differently, or reports a different remainder (a second trader took a unit in the same tick),
     * the authority's numbers are the ones both engines must agree on. A listing the authority says
     * is empty is removed rather than kept at quantity 0, which is how the shelf reads everywhere
     * else in this class.
     *
     * <p>Refusals do <b>not</b> come through here: nothing moved on the authority's shelf, so the
     * guest's model is already right and its rollback is a local-cargo matter.
     */
    public synchronized void reconcile(String marketId, String submarketId, ItemKind kind,
                                      String itemId, int remaining, float unitPrice) {
        ShopKey shopKey = new ShopKey(marketId, submarketId);
        Map<String, StockItem> stock = stockByShop.get(shopKey);
        if (stock == null) {
            return;
        }
        String key = Objects.requireNonNull(kind, "kind").name() + ":"
                + requireText(itemId, "itemId");
        StockItem existing = stock.get(key);
        if (existing == null) {
            return;
        }
        if (remaining <= 0) {
            stock.remove(key);
            return;
        }
        stock.put(key, new StockItem(kind, existing.itemId(), remaining,
                unitPrice > 0f ? unitPrice : existing.unitPrice(), existing.detail()));
    }

    // ---- Hire detection (Phase 12c gap 2d) ------------------------------------------------------

    /** Split of a market's previously-applied hireable pool into "was hired" and "still there". */
    public record HireDiff(Map<String, ItemKind> hired, Map<String, ItemKind> remaining) {
    }

    /**
     * The engine fires no event when a player hires an officer, mercenary or administrator, so the
     * acting client detects its own hires by diffing: anyone the last snapshot put in the pool who is
     * no longer hireable when the market screen closes was hired.
     *
     * <p>One-directional on purpose. A person appearing who was <em>not</em> in the applied set is not
     * a hire and is not reported — that is the local {@code OfficerManagerEvent} rolling its own
     * candidate, which the next host snapshot will overwrite anyway.
     *
     * @param applied        personId -&gt; the kind it was listed as, as of the last applied snapshot
     * @param stillHireable  the person ids currently flagged hireable at that market
     */
    public static HireDiff diffHires(Map<String, ItemKind> applied, Set<String> stillHireable) {
        Map<String, ItemKind> hired = new LinkedHashMap<>();
        Map<String, ItemKind> remaining = new LinkedHashMap<>();
        if (applied != null) {
            for (Map.Entry<String, ItemKind> entry : applied.entrySet()) {
                if (stillHireable != null && stillHireable.contains(entry.getKey())) {
                    remaining.put(entry.getKey(), entry.getValue());
                } else {
                    hired.put(entry.getKey(), entry.getValue());
                }
            }
        }
        return new HireDiff(hired, remaining);
    }

    // ---- Snapshot encoding (single delimited string carried over TCP) -------------------------

    public static String encodeStock(List<StockItem> items) {
        StringBuilder out = new StringBuilder(32 + (items == null ? 0 : items.size()) * 24);
        out.append(items == null ? 0 : items.size());
        if (items != null) {
            for (StockItem item : items) {
                out.append('\n')
                        .append(item.kind().name())
                        .append('|').append(CoopDelimited.field(item.itemId()))
                        .append('|').append(item.quantity())
                        .append('|').append(Float.toString(item.unitPrice()))
                        .append('|').append(CoopDelimited.field(item.detail()));
            }
        }
        return out.toString();
    }

    public static List<StockItem> decodeStock(String encoded) {
        Objects.requireNonNull(encoded, "encoded");
        String[] lines = encoded.split("\n", -1);
        int count = Integer.parseInt(lines[0].trim());
        if (lines.length - 1 < count) {
            throw new IllegalArgumentException("Declared " + count + " stock items but only "
                    + (lines.length - 1) + " lines present");
        }
        List<StockItem> items = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            List<String> f = CoopDelimited.split(lines[i + 1]);
            if (f.size() != 5) {
                throw new IllegalArgumentException("Expected 5 stock fields, got " + f.size());
            }
            items.add(new StockItem(ItemKind.valueOf(f.get(0)), f.get(1),
                    Integer.parseInt(f.get(2).trim()), Float.parseFloat(f.get(3).trim()), f.get(4)));
        }
        return items;
    }

}
