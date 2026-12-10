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
 * <p>The store is payload-agnostic. Every entry is tagged with a {@link Kind} - market stock, an NPC
 * set, a wreck set or a combat state - and carries either the assembled text of a market stock
 * string or an opaque {@code byte[]} body. Kinds never see each other: two entries may share a cell
 * and a part and still be different entries when their kinds differ. The original market calls
 * ({@link #put}, {@link #get}, {@link #all}, {@link #has}) are the {@link Kind#MARKET_STOCK} view of
 * the same store, so existing callers keep their semantics.
 *
 * <p>Entries expire, because a market that has been ticking for hours must not be re-opened against a
 * stale shelf; and the store is bounded, because a long campaign visits many markets. The bound is
 * shared across kinds - the whole cache is one budget, not one budget per kind.
 */
public final class CoopCellSnapshotCache {

    /** How long a cached cell is worth adopting. */
    public static final long TTL_MILLIS = 10L * 60L * 1000L;

    /** How many cell states are kept in total; the oldest are evicted first. */
    public static final int CAPACITY = 64;

    /** What a cached cell state describes. */
    public enum Kind {
        /** One submarket's assembled stock, the P9 trade screen head start. */
        MARKET_STOCK,
        /** A set of NPC fleets present in a cell. */
        NPC_SET,
        /** A set of wrecks present in a cell. */
        WRECK_SET,
        /** A live-combat state of a cell. */
        COMBAT_STATE
    }

    /**
     * One cached cell state, whatever kind it is.
     *
     * @param kind      what the payload describes
     * @param cellKey   which cell (market id, system/location key, combat room)
     * @param part      which part of the cell (submarket, chunk/set index, frame slot)
     * @param text      the assembled market stock string, or empty for byte payloads
     * @param bytes     the opaque payload, or null for text payloads; copied on write and read
     * @param partCount how many parts the host's open consisted of, for the sync gate
     * @param atMillis  when it was applied here
     */
    public record Entry(Kind kind, String cellKey, String part, String text, byte[] bytes,
                        int partCount, long atMillis) {
        public Entry {
            kind = kind == null ? Kind.MARKET_STOCK : kind;
            cellKey = cellKey == null ? "" : cellKey.trim();
            part = part == null ? "" : part.trim();
            text = text == null ? "" : text;
            partCount = Math.max(1, partCount);
            if (bytes != null) {
                byte[] copy = new byte[bytes.length];
                System.arraycopy(bytes, 0, copy, 0, bytes.length);
                bytes = copy;
            }
        }

        /** The opaque payload; a copy, so a caller cannot mutate the cached state. */
        @Override
        public byte[] bytes() {
            return bytes == null ? null : bytes.clone();
        }

        /** The P9 name for the market side of a cell: the submarket id. */
        public String submarketId() {
            return part;
        }

        /** The P9 name for the market payload: the assembled stock string. */
        public String stock() {
            return text;
        }

        /** The P9 name for how many submarkets the host's open consisted of. */
        public int submarketCount() {
            return partCount;
        }

        /** Whether this entry may still be adopted at {@code nowMillis}. */
        public boolean usableAt(long nowMillis) {
            boolean hasPayload = bytes != null ? bytes.length > 0 : !text.isEmpty();
            return hasPayload && nowMillis >= atMillis && nowMillis - atMillis <= TTL_MILLIS;
        }
    }

    private final Map<String, Entry> entries = new LinkedHashMap<>();

    public CoopCellSnapshotCache() {
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }

    private static Kind kindOrMarket(Kind kind) {
        return kind == null ? Kind.MARKET_STOCK : kind;
    }

    private static String key(Kind kind, String cellKey, String part) {
        return kindOrMarket(kind).name() + "|" + cellKey + "|" + part;
    }

    /** Remembers what a market snapshot just applied. Ignores blank ids and blank stock. */
    public void put(String marketId, String submarketId, String stock, int submarketCount,
                    long nowMillis) {
        store(Kind.MARKET_STOCK, marketId, submarketId, stock, null, submarketCount, nowMillis);
    }

    /**
     * Remembers an opaque payload for any cell kind. Ignores blank ids and null/empty payloads. A
     * null kind is treated as {@link Kind#MARKET_STOCK}, the same default an {@link Entry} uses.
     */
    public void putBytes(Kind kind, String cellKey, String part, byte[] payload, int partCount,
                         long nowMillis) {
        store(kind, cellKey, part, null, payload, partCount, nowMillis);
    }

    private void store(Kind kind, String cellKey, String part, String text, byte[] payload,
                       int partCount, long nowMillis) {
        String cell = normalize(cellKey);
        String slot = normalize(part);
        String value = text == null ? "" : text;
        boolean hasText = !value.isEmpty();
        boolean hasBytes = payload != null && payload.length > 0;
        if (cell.isEmpty() || slot.isEmpty() || (!hasText && !hasBytes)) {
            return;
        }
        Kind k = kindOrMarket(kind);
        String key = key(k, cell, slot);
        entries.remove(key);
        entries.put(key, new Entry(k, cell, slot, value, payload, partCount, nowMillis));
        while (entries.size() > CAPACITY) {
            Iterator<String> oldest = entries.keySet().iterator();
            if (!oldest.hasNext()) {
                break;
            }
            oldest.next();
            oldest.remove();
        }
    }

    /** The cached market stock of one submarket, or null when absent, expired or blank. */
    public Entry get(String marketId, String submarketId, long nowMillis) {
        Entry entry = getEntry(Kind.MARKET_STOCK, marketId, submarketId, nowMillis);
        return entry == null || entry.text.isEmpty() ? null : entry;
    }

    /** The cached opaque payload of one part of a cell, or null when absent, expired or empty. */
    public byte[] getBytes(Kind kind, String cellKey, String part, long nowMillis) {
        Entry entry = getEntry(kind, cellKey, part, nowMillis);
        if (entry == null || entry.bytes == null || entry.bytes.length == 0) {
            return null;
        }
        return entry.bytes();
    }

    private Entry getEntry(Kind kind, String cellKey, String part, long nowMillis) {
        String key = key(kind, normalize(cellKey), normalize(part));
        Entry entry = entries.get(key);
        if (entry == null) {
            return null;
        }
        if (!entry.usableAt(nowMillis)) {
            entries.remove(key);
            return null;
        }
        return entry;
    }

    /** Every fresh market submarket of one market, in insertion order. */
    public List<Entry> all(String marketId, long nowMillis) {
        List<Entry> shops = new ArrayList<>();
        for (Entry entry : all(Kind.MARKET_STOCK, marketId, nowMillis)) {
            if (!entry.text.isEmpty()) {
                shops.add(entry);
            }
        }
        return shops;
    }

    /** Every fresh part of one kind of cell, in insertion order. */
    public List<Entry> all(Kind kind, String cellKey, long nowMillis) {
        Kind k = kindOrMarket(kind);
        String prefix = k.name() + "|" + normalize(cellKey) + "|";
        List<Entry> fresh = new ArrayList<>();
        for (Map.Entry<String, Entry> stored : List.copyOf(entries.entrySet())) {
            if (!stored.getKey().startsWith(prefix)) {
                continue;
            }
            if (!stored.getValue().usableAt(nowMillis)) {
                entries.remove(stored.getKey());
                continue;
            }
            fresh.add(stored.getValue());
        }
        return fresh;
    }

    /** Whether anything fresh is cached for this market - the check the gate does first. */
    public boolean has(String marketId, long nowMillis) {
        return !all(marketId, nowMillis).isEmpty();
    }

    /** Whether anything fresh of this kind is cached for the cell. */
    public boolean has(Kind kind, String cellKey, long nowMillis) {
        return !all(kind, cellKey, nowMillis).isEmpty();
    }

    /**
     * Drops every entry that can no longer be adopted at {@code nowMillis}. Eager cleanup for a
     * moment the caller knows is worth paying for - reads still expire lazily on their own.
     *
     * @return how many entries were dropped
     */
    public int prune(long nowMillis) {
        int removed = 0;
        Iterator<Map.Entry<String, Entry>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext()) {
            if (!iterator.next().getValue().usableAt(nowMillis)) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }

    public int size() {
        return entries.size();
    }

    public void clear() {
        entries.clear();
    }
}
