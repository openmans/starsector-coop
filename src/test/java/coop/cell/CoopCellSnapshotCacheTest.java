package coop.cell;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P9: the cached canonical state of a cell is a head start on re-entry, never a source of truth. The
 * rules that matter are expiry, bounding, "one market's cache never leaks into another's" and, now
 * that the store serves every cell kind, "one kind never leaks into another".
 */
class CoopCellSnapshotCacheTest {

    private static final long T0 = 5_000_000L;

    @Test
    void whatASnapshotAppliedComesBackOnReEntry() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put("eochu_bres", "open_market", "COMMODITY|1|2;", 2, T0);

        CoopCellSnapshotCache.Entry entry = cache.get("eochu_bres", "open_market", T0 + 1_000L);

        assertNotNull(entry);
        assertEquals("COMMODITY|1|2;", entry.stock());
        assertEquals(2, entry.submarketCount());
    }

    @Test
    void aStaleCellIsNotAdopted() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put("eochu_bres", "open_market", "X|1|1;", 1, T0);

        assertNull(cache.get("eochu_bres", "open_market",
                T0 + CoopCellSnapshotCache.TTL_MILLIS + 1L),
                "a shelf that has been ticking for hours must not be re-opened from the cache");
    }

    @Test
    void marketsDoNotLeakIntoEachOther() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put("eochu_bres", "open_market", "A|1|1;", 1, T0);
        cache.put("jangala", "open_market", "B|1|1;", 1, T0);

        assertTrue(cache.has("eochu_bres", T0));
        assertEquals(1, cache.all("eochu_bres", T0).size());
        assertEquals("B|1|1;", cache.get("jangala", "open_market", T0).stock());
        assertFalse(cache.has("corvus", T0));
    }

    @Test
    void aNewerSnapshotReplacesTheOlderOne() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put("eochu_bres", "open_market", "OLD|1|1;", 1, T0);
        cache.put("eochu_bres", "open_market", "NEW|1|1;", 2, T0 + 500L);

        assertEquals("NEW|1|1;", cache.get("eochu_bres", "open_market", T0 + 600L).stock());
        assertEquals(1, cache.size(), "the same cell is one entry, not two");
    }

    @Test
    void theStoreIsBounded() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        for (int i = 0; i < CoopCellSnapshotCache.CAPACITY * 2; i++) {
            cache.put("market-" + i, "open_market", "X|" + i + "|1;", 1, T0 + i);
        }
        assertEquals(CoopCellSnapshotCache.CAPACITY, cache.size(), "a long campaign visits many markets");
        assertNull(cache.get("market-0", "open_market", T0),
                "the oldest entry is the one evicted");
        assertNotNull(cache.get("market-" + (CoopCellSnapshotCache.CAPACITY * 2 - 1),
                "open_market", T0 + 1_000L));
    }

    @Test
    void blankOrEmptyInputIsIgnored() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put("", "open_market", "X|1|1;", 1, T0);
        cache.put("eochu_bres", "", "X|1|1;", 1, T0);
        cache.put("eochu_bres", "open_market", "", 1, T0);
        assertEquals(0, cache.size());
        assertNull(cache.get("eochu_bres", "open_market", T0));
    }

    @Test
    void allReturnsOnlyThatMarketsFreshShops() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put("eochu_bres", "open_market", "A|1|1;", 2, T0);
        cache.put("eochu_bres", "black_market", "B|1|1;", 2, T0);
        cache.put("jangala", "open_market", "C|1|1;", 1, T0);

        List<CoopCellSnapshotCache.Entry> shops = cache.all("eochu_bres", T0 + 10L);

        assertEquals(2, shops.size());
        assertTrue(shops.stream().anyMatch(e -> e.submarketId().equals("open_market")));
        assertTrue(shops.stream().anyMatch(e -> e.submarketId().equals("black_market")));
    }

    @Test
    void aBytePayloadComesBackOnReEntry() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.putBytes(CoopCellSnapshotCache.Kind.NPC_SET, "corvus", "set-0",
                new byte[]{7, 0, 42, -1}, 3, T0);

        assertArrayEquals(new byte[]{7, 0, 42, -1},
                cache.getBytes(CoopCellSnapshotCache.Kind.NPC_SET, "corvus", "set-0", T0 + 1_000L));

        List<CoopCellSnapshotCache.Entry> sets =
                cache.all(CoopCellSnapshotCache.Kind.NPC_SET, "corvus", T0 + 1_000L);
        assertEquals(1, sets.size());
        assertEquals(CoopCellSnapshotCache.Kind.NPC_SET, sets.get(0).kind());
        assertEquals("set-0", sets.get(0).part());
        assertEquals(3, sets.get(0).partCount());
    }

    @Test
    void theBytePayloadIsCopiedBothWays() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        byte[] payload = {1, 2, 3};
        cache.putBytes(CoopCellSnapshotCache.Kind.WRECK_SET, "corvus", "0", payload, 1, T0);
        payload[0] = 99;

        byte[] firstRead = cache.getBytes(CoopCellSnapshotCache.Kind.WRECK_SET, "corvus", "0", T0);
        assertArrayEquals(new byte[]{1, 2, 3}, firstRead, "the cache keeps its own copy");
        firstRead[0] = 77;
        assertArrayEquals(new byte[]{1, 2, 3},
                cache.getBytes(CoopCellSnapshotCache.Kind.WRECK_SET, "corvus", "0", T0),
                "a caller cannot mutate the cached state through a read");
    }

    @Test
    void kindsDoNotLeakIntoEachOther() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put("eochu_bres", "open_market", "A|1|1;", 1, T0);
        cache.putBytes(CoopCellSnapshotCache.Kind.NPC_SET, "eochu_bres", "open_market",
                new byte[]{1}, 1, T0);
        cache.putBytes(CoopCellSnapshotCache.Kind.WRECK_SET, "eochu_bres", "open_market",
                new byte[]{2}, 1, T0);
        cache.putBytes(CoopCellSnapshotCache.Kind.COMBAT_STATE, "eochu_bres", "open_market",
                new byte[]{3}, 1, T0);

        assertArrayEquals(new byte[]{1}, cache.getBytes(
                CoopCellSnapshotCache.Kind.NPC_SET, "eochu_bres", "open_market", T0));
        assertArrayEquals(new byte[]{2}, cache.getBytes(
                CoopCellSnapshotCache.Kind.WRECK_SET, "eochu_bres", "open_market", T0));
        assertArrayEquals(new byte[]{3}, cache.getBytes(
                CoopCellSnapshotCache.Kind.COMBAT_STATE, "eochu_bres", "open_market", T0));
        assertNull(cache.getBytes(CoopCellSnapshotCache.Kind.MARKET_STOCK,
                "eochu_bres", "open_market", T0), "a text stock is not a byte payload");
        assertEquals("A|1|1;", cache.get("eochu_bres", "open_market", T0).stock(),
                "byte kinds do not displace market stock sharing their cell and part");
        assertEquals(1, cache.all("eochu_bres", T0).size(),
                "the text all() view sees market stock only");
        assertTrue(cache.has(CoopCellSnapshotCache.Kind.NPC_SET, "eochu_bres", T0));
        assertFalse(cache.has(CoopCellSnapshotCache.Kind.NPC_SET, "jangala", T0));
    }

    @Test
    void theCapacityBoundIsSharedAcrossKinds() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        for (int i = 0; i < CoopCellSnapshotCache.CAPACITY * 2; i++) {
            if ((i & 1) == 0) {
                cache.put("market-" + i, "open_market", "X|" + i + "|1;", 1, T0 + i);
            } else {
                cache.putBytes(CoopCellSnapshotCache.Kind.NPC_SET, "cell-" + i, "0",
                        new byte[]{(byte) i}, 1, T0 + i);
            }
        }

        assertEquals(CoopCellSnapshotCache.CAPACITY, cache.size(),
                "one budget for all kinds, not one budget per kind");
        assertNull(cache.get("market-0", "open_market", T0 + 1_000L),
                "the oldest entry overall is evicted, whichever kind it is");
        assertNull(cache.getBytes(CoopCellSnapshotCache.Kind.NPC_SET, "cell-1", "0", T0 + 1_000L));
        assertNotNull(cache.get("market-" + (CoopCellSnapshotCache.CAPACITY * 2 - 2),
                "open_market", T0 + 1_000L));
        assertNotNull(cache.getBytes(CoopCellSnapshotCache.Kind.NPC_SET,
                "cell-" + (CoopCellSnapshotCache.CAPACITY * 2 - 1), "0", T0 + 1_000L));
    }

    @Test
    void aStaleByteCellIsNotAdoptedAndIsDropped() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.putBytes(CoopCellSnapshotCache.Kind.COMBAT_STATE, "room-1", "0",
                new byte[]{1}, 1, T0);

        assertNull(cache.getBytes(CoopCellSnapshotCache.Kind.COMBAT_STATE, "room-1", "0",
                T0 + CoopCellSnapshotCache.TTL_MILLIS + 1L));
        assertEquals(0, cache.size(), "a failed read drops the expired entry");
    }

    @Test
    void pruneDropsOnlyExpiredEntries() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put("old-market", "open_market", "A|1|1;", 1, T0);
        cache.putBytes(CoopCellSnapshotCache.Kind.WRECK_SET, "old-cell", "0",
                new byte[]{1}, 1, T0);
        cache.put("fresh-market", "open_market", "B|1|1;", 1,
                T0 + CoopCellSnapshotCache.TTL_MILLIS);

        assertEquals(2, cache.prune(T0 + CoopCellSnapshotCache.TTL_MILLIS + 1L));
        assertEquals(1, cache.size());

        assertNull(cache.get("old-market", "open_market",
                T0 + CoopCellSnapshotCache.TTL_MILLIS + 1L));
        assertNull(cache.getBytes(CoopCellSnapshotCache.Kind.WRECK_SET, "old-cell", "0",
                T0 + CoopCellSnapshotCache.TTL_MILLIS + 1L));
        assertNotNull(cache.get("fresh-market", "open_market",
                T0 + CoopCellSnapshotCache.TTL_MILLIS + 2L));
        assertEquals(0, cache.prune(T0 + CoopCellSnapshotCache.TTL_MILLIS + 2L),
                "nothing fresh is dropped");
    }

    @Test
    void blankOrEmptyByteInputIsIgnored() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.putBytes(CoopCellSnapshotCache.Kind.NPC_SET, "", "0", new byte[]{1}, 1, T0);
        cache.putBytes(CoopCellSnapshotCache.Kind.NPC_SET, "corvus", "", new byte[]{1}, 1, T0);
        cache.putBytes(CoopCellSnapshotCache.Kind.NPC_SET, "corvus", "0", null, 1, T0);
        cache.putBytes(CoopCellSnapshotCache.Kind.NPC_SET, "corvus", "0", new byte[0], 1, T0);

        assertEquals(0, cache.size());
        assertNull(cache.getBytes(CoopCellSnapshotCache.Kind.NPC_SET, "corvus", "0", T0));
    }
}
