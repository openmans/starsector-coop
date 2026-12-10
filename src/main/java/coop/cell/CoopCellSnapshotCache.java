package coop.cell;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P9: the last canonical state of a cell, kept so a player who comes back into it does not have to
 * wait for the host to describe it again.
 *
 * <p>Today this is used for markets: the guest caches the stock a {@code MARKET_SNAPSHOT} applied, and
 * when it docks at that market again - after a reconnect, a jump out and back, or a session that
 * dropped mid-dock - the trade screen opens from the cached authoritative stock instead of sitting
 * behind the sync gate until the host answers. The host's next snapshot still wins: the cache is a
 * head start, never a source of truth.
 *
 * <p>Entries expire, because a market that has been ticking for hours must not be re-opened against a
 * stale shelf; and the store is bounded, because a long campaign visits many markets.
 */
public final class CoopCellSnapshotCache {

    /** How long a cached cell is worth adopting. */
    public static final long TTL_MILLIS = 10L * 60L * 1000L;

    /** How many submarket states are kept; the oldest are evicted first. */
    public static final int CAPACITY = 64;

    /**
     * One cached submarket.
     *
     * @param submarketId    which shop of the market
     * @param stock          the assembled stock string exactly as the snapshot carried it
     * @param submarketCount how many submarkets the host's open consisted of, for the sync gate
     * @param atMillis       when it was applied here
     */
    public record Entry(String submarketId, String stock, int submarketCount, long atMillis) {
        public Entry {
            submarketId = submarketId == null ? "" : submarketId.trim();
            stock = stock == null ? "" : stock;
        }

        /** Whether this entry may still be adopted at {@code nowMillis}. */
        public boolean usableAt(long nowMillis) {
            return !stock.isEmpty() && nowMillis >= atMillis && nowMillis - atMillis <= TTL_MILLIS;
        }
    }

    private final Map<String, Entry> entries = new LinkedHashMap<>();

    public CoopCellSnapshotCache() {
    }

    private static String key(String marketId, String submarketId) {
        return (marketId == null ? "" : marketId.trim()) + "|"
                + (submarketId == null ? "" : submarketId.trim());
    }

    /** Remembers what a snapshot just applied. Ignores blank ids and blank stock. */
    public void put(String marketId, String submarketId, String stock, int submarketCount,
                    long nowMillis) {
        String market = marketId == null ? "" : marketId.trim();
        String sub = submarketId == null ? "" : submarketId.trim();
        if (market.isEmpty() || sub.isEmpty() || stock == null || stock.isEmpty()) {
            return;
        }
        String key = key(market, sub);
        entries.remove(key);
        entries.put(key, new Entry(sub, stock, Math.max(1, submarketCount), nowMillis));
        while (entries.size() > CAPACITY) {
            Iterator<String> oldest = entries.keySet().iterator();
            if (!oldest.hasNext()) {
                break;
            }
            oldest.next();
            oldest.remove();
        }
    }

    /** The cached state of one submarket, or null when absent, expired or blank. */
    public Entry get(String marketId, String submarketId, long nowMillis) {
        Entry entry = entries.get(key(marketId, submarketId));
        if (entry == null) {
            return null;
        }
        if (!entry.usableAt(nowMillis)) {
            entries.remove(key(marketId, submarketId));
            return null;
        }
        return entry;
    }

    /** Every fresh submarket of one market, in insertion order. */
    public List<Entry> all(String marketId, long nowMillis) {
        String market = marketId == null ? "" : marketId.trim();
        List<Entry> fresh = new ArrayList<>();
        for (Map.Entry<String, Entry> entry : List.copyOf(entries.entrySet())) {
            if (!entry.getKey().startsWith(market + "|")) {
                continue;
            }
            if (!entry.getValue().usableAt(nowMillis)) {
                entries.remove(entry.getKey());
                continue;
            }
            fresh.add(entry.getValue());
        }
        return fresh;
    }

    /** Whether anything fresh is cached for this market - the check the gate does first. */
    public boolean has(String marketId, long nowMillis) {
        return !all(marketId, nowMillis).isEmpty();
    }

    public int size() {
        return entries.size();
    }

    public void clear() {
        entries.clear();
    }
}
