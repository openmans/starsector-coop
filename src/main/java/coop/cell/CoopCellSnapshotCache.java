package coop.cell;

import java.util.ArrayList;
import java.util.Arrays;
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
 * <p><b>Every entry is filed under a {@link CoopCellPolicy.Kind}</b>, and
 * {@link CoopCellPolicy#travelsOverWire} is consulted on every write: a {@code LOCAL} kind (the
 * player's own fleet, cargo, fit, screen, pause, camera) is refused outright - it never crossed the
 * wire, so there is nothing to remember and nothing to hand back. The kind is part of the key, so two
 * kinds describing the same cell never overwrite each other.
 *
 * <p>The body is payload-agnostic: assembled market text ({@link #put}) or an opaque byte body
 * ({@link #putBytes}) for the parts that will not be a string (an NPC set, a wreck set, a combat
 * state). Entries expire, because a shelf that has been ticking for hours must not be re-opened
 * against stale data; and the store is bounded, with one shared budget across kinds.
 */
public final class CoopCellSnapshotCache {

    /** How long a cached cell is worth adopting. */
    public static final long TTL_MILLIS = 10L * 60L * 1000L;

    /** How many cell states are kept in total; the oldest are evicted first. */
    public static final int CAPACITY = 64;

    /**
     * One cached cell state, whatever kind it is.
     *
     * @param kind       what this describes, from the P0 registry
     * @param cellKey    the cell (a market id, a system id, the hyperspace key)
     * @param part       the part of the cell (a submarket id, a fragment index, "")
     * @param text       assembled text body, or "" for a byte body
     * @param bytes      opaque byte body, or an empty array for a text body
     * @param partCount  how many parts the whole state consists of, for the sync gate
     * @param atMillis   when it was applied here
     */
    public record Entry(CoopCellPolicy.Kind kind, String cellKey, String part, String text,
                        byte[] bytes, int partCount, long atMillis) {
        public Entry {
            cellKey = cellKey == null ? "" : cellKey.trim();
            part = part == null ? "" : part.trim();
            text = text == null ? "" : text;
            bytes = bytes == null ? new byte[0] : bytes.clone();
        }

        /** Market alias: the shop this entry belongs to. */
        public String submarketId() {
            return part;
        }

        /** Market alias: the assembled stock string. */
        public String stock() {
            return text;
        }

        /** Market alias: how many shops the host's open consisted of. */
        public int submarketCount() {
            return partCount;
        }

        /** Whether this entry may still be adopted at {@code nowMillis}. */
        public boolean usableAt(long nowMillis) {
            return hasBody() && nowMillis >= atMillis && nowMillis - atMillis <= TTL_MILLIS;
        }

        /** Whether there is a body to hand back at all. */
        public boolean hasBody() {
            return !text.isEmpty() || bytes.length > 0;
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof Entry entry)) {
                return false;
            }
            return kind == entry.kind && cellKey.equals(entry.cellKey) && part.equals(entry.part)
                    && text.equals(entry.text) && Arrays.equals(bytes, entry.bytes)
                    && partCount == entry.partCount && atMillis == entry.atMillis;
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(kind, cellKey, part, text, Arrays.hashCode(bytes),
                    partCount, atMillis);
        }

        @Override
        public String toString() {
            return "Entry[" + kind + " " + cellKey + "/" + part + " " + partCount + "p]";
        }
    }

    private final Map<String, Entry> entries = new LinkedHashMap<>();

    public CoopCellSnapshotCache() {
    }

    /** Whether this cache may keep state of that kind - false for every {@code LOCAL} kind. */
    public boolean accepts(CoopCellPolicy.Kind kind) {
        return kind != null && CoopCellPolicy.travelsOverWire(kind);
    }

    private static String key(CoopCellPolicy.Kind kind, String cellKey, String part) {
        return kind + "|" + (cellKey == null ? "" : cellKey.trim()) + "|"
                + (part == null ? "" : part.trim());
    }

    /** Remembers an assembled text body (a market's stock). Refused for a LOCAL kind. */
    public void put(CoopCellPolicy.Kind kind, String cellKey, String part, String text, int partCount,
                    long nowMillis) {
        if (text == null || text.isEmpty()) {
            return;
        }
        if (part == null || part.trim().isEmpty()) {
            // A text body is always addressed to a part (a shop, a fragment); a blank part is a
            // caller bug, not a whole-cell payload.
            return;
        }
        store(new Entry(kind, cellKey, part, text, null, Math.max(1, partCount), nowMillis));
    }

    /** Remembers an opaque byte body (an NPC set, a wreck set, a combat state). */
    public void putBytes(CoopCellPolicy.Kind kind, String cellKey, String part, byte[] payload,
                         int partCount, long nowMillis) {
        if (payload == null || payload.length == 0) {
            return;
        }
        store(new Entry(kind, cellKey, part, "", payload, Math.max(1, partCount), nowMillis));
    }

    private void store(Entry entry) {
        String cell = entry.cellKey();
        if (cell.isEmpty() || !entry.hasBody()) {
            return;
        }
        if (!accepts(entry.kind())) {
            return;
        }
        String key = key(entry.kind(), cell, entry.part());
        entries.remove(key);
        entries.put(key, entry);
        while (entries.size() > CAPACITY) {
            Iterator<String> oldest = entries.keySet().iterator();
            if (!oldest.hasNext()) {
                break;
            }
            oldest.next();
            oldest.remove();
        }
    }

    /** The cached state of one part, or null when absent, expired, blank or of a refused kind. */
    public Entry get(CoopCellPolicy.Kind kind, String cellKey, String part, long nowMillis) {
        if (!accepts(kind)) {
            return null;
        }
        String key = key(kind, cellKey, part);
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

    /** The cached byte body of one part, or null. */
    public byte[] getBytes(CoopCellPolicy.Kind kind, String cellKey, String part, long nowMillis) {
        Entry entry = get(kind, cellKey, part, nowMillis);
        return entry == null || entry.bytes().length == 0 ? null : entry.bytes();
    }

    /** Every fresh part of one cell of that kind, in insertion order. */
    public List<Entry> all(CoopCellPolicy.Kind kind, String cellKey, long nowMillis) {
        if (!accepts(kind)) {
            return List.of();
        }
        String prefix = kind + "|" + (cellKey == null ? "" : cellKey.trim()) + "|";
        List<Entry> fresh = new ArrayList<>();
        for (Map.Entry<String, Entry> entry : List.copyOf(entries.entrySet())) {
            if (!entry.getKey().startsWith(prefix)) {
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

    /** Whether anything fresh is cached for this cell and kind. */
    public boolean has(CoopCellPolicy.Kind kind, String cellKey, long nowMillis) {
        return !all(kind, cellKey, nowMillis).isEmpty();
    }

    /** Drops every expired entry now; returns how many went. */
    public int prune(long nowMillis) {
        int before = entries.size();
        Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            if (!it.next().getValue().usableAt(nowMillis)) {
                it.remove();
            }
        }
        return before - entries.size();
    }

    public int size() {
        return entries.size();
    }

    public void clear() {
        entries.clear();
    }
}
