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
 * P9 + P0: the cached canonical state of a cell is a head start on re-entry, never a source of truth,
 * and only for state that actually travels. The rules that matter here: expiry, one shared budget,
 * kind isolation, byte bodies for the non-text cell kinds, and a {@code LOCAL} kind being refused
 * outright (the player's own fleet never crossed the wire, so there is nothing to remember).
 */
class CoopCellSnapshotCacheTest {

    private static final long T0 = 5_000_000L;
    private static final CoopCellPolicy.Kind MARKET = CoopCellPolicy.Kind.COLONY_CHANGE;
    private static final CoopCellPolicy.Kind NPC = CoopCellPolicy.Kind.NPC_FLEETS;

    @Test
    void whatASnapshotAppliedComesBackOnReEntry() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put(MARKET, "eochu_bres", "open_market", "COMMODITY|1|2;", 2, T0);

        CoopCellSnapshotCache.Entry entry = cache.get(MARKET, "eochu_bres", "open_market", T0 + 1_000L);

        assertNotNull(entry);
        assertEquals("COMMODITY|1|2;", entry.stock());
        assertEquals("open_market", entry.submarketId());
        assertEquals(2, entry.submarketCount());
    }

    @Test
    void aStaleCellIsNotAdopted() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put(MARKET, "eochu_bres", "open_market", "X|1|1;", 1, T0);

        assertNull(cache.get(MARKET, "eochu_bres", "open_market",
                T0 + CoopCellSnapshotCache.TTL_MILLIS + 1L),
                "a shelf that has been ticking for hours must not be re-opened from the cache");
    }

    @Test
    void marketsDoNotLeakIntoEachOther() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put(MARKET, "eochu_bres", "open_market", "A|1|1;", 1, T0);
        cache.put(MARKET, "jangala", "open_market", "B|1|1;", 1, T0);

        assertTrue(cache.has(MARKET, "eochu_bres", T0));
        assertEquals(1, cache.all(MARKET, "eochu_bres", T0).size());
        assertEquals("B|1|1;", cache.get(MARKET, "jangala", "open_market", T0).stock());
        assertFalse(cache.has(MARKET, "corvus", T0));
    }

    @Test
    void aNewerSnapshotReplacesTheOlderOne() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put(MARKET, "eochu_bres", "open_market", "OLD|1|1;", 1, T0);
        cache.put(MARKET, "eochu_bres", "open_market", "NEW|1|1;", 2, T0 + 500L);

        assertEquals("NEW|1|1;", cache.get(MARKET, "eochu_bres", "open_market", T0 + 600L).stock());
        assertEquals(1, cache.size(), "the same cell is one entry, not two");
    }

    @Test
    void theStoreIsBounded() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        for (int i = 0; i < CoopCellSnapshotCache.CAPACITY * 2; i++) {
            cache.put(MARKET, "market-" + i, "open_market", "X|" + i + "|1;", 1, T0 + i);
        }
        assertEquals(CoopCellSnapshotCache.CAPACITY, cache.size(),
                "a long campaign visits many markets");
        assertNull(cache.get(MARKET, "market-0", "open_market", T0),
                "the oldest entry is the one evicted");
        assertNotNull(cache.get(MARKET, "market-" + (CoopCellSnapshotCache.CAPACITY * 2 - 1),
                "open_market", T0 + 1_000L));
    }

    @Test
    void blankOrEmptyInputIsIgnored() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put(MARKET, "", "open_market", "X|1|1;", 1, T0);
        cache.put(MARKET, "eochu_bres", "", "X|1|1;", 1, T0);
        cache.put(MARKET, "eochu_bres", "open_market", "", 1, T0);
        assertEquals(0, cache.size());
        assertNull(cache.get(MARKET, "eochu_bres", "open_market", T0));
    }

    @Test
    void allReturnsOnlyThatMarketsFreshShops() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put(MARKET, "eochu_bres", "open_market", "A|1|1;", 2, T0);
        cache.put(MARKET, "eochu_bres", "black_market", "B|1|1;", 2, T0);
        cache.put(MARKET, "jangala", "open_market", "C|1|1;", 1, T0);

        List<CoopCellSnapshotCache.Entry> shops = cache.all(MARKET, "eochu_bres", T0 + 10L);

        assertEquals(2, shops.size());
        assertTrue(shops.stream().anyMatch(e -> e.submarketId().equals("open_market")));
        assertTrue(shops.stream().anyMatch(e -> e.submarketId().equals("black_market")));
    }

    @Test
    void aByteBodyRoundTripsAndIsCopied() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        byte[] payload = {1, 2, 3, 4};
        cache.putBytes(NPC, "core:jangala", "part-0", payload, 2, T0);
        payload[0] = 99;

        assertArrayEquals(new byte[]{1, 2, 3, 4}, cache.getBytes(NPC, "core:jangala", "part-0", T0),
                "the cache must not alias the caller's array");
        assertEquals(2, cache.get(NPC, "core:jangala", "part-0", T0).partCount());
    }

    @Test
    void kindsNeverSeeEachOther() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put(MARKET, "core:jangala", "part-0", "STOCK|1|1;", 1, T0);
        cache.putBytes(NPC, "core:jangala", "part-0", new byte[]{7}, 1, T0);

        assertEquals("STOCK|1|1;", cache.get(MARKET, "core:jangala", "part-0", T0).stock());
        assertArrayEquals(new byte[]{7}, cache.getBytes(NPC, "core:jangala", "part-0", T0));
        assertEquals(2, cache.size(), "same cell and part, two kinds, two entries");
    }

    @Test
    void aLocalKindIsRefusedOutright() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        for (CoopCellPolicy.Kind local : List.of(CoopCellPolicy.Kind.OWN_FLEET,
                CoopCellPolicy.Kind.OWN_CARGO, CoopCellPolicy.Kind.OWN_SCREEN,
                CoopCellPolicy.Kind.OWN_PAUSE)) {
            assertFalse(cache.accepts(local), local + " never crossed the wire");
            cache.put(local, "cell", "part", "X|1|1;", 1, T0);
            assertNull(cache.get(local, "cell", "part", T0), local + " must not be cacheable");
        }
        assertEquals(0, cache.size());
    }

    @Test
    void everySharedKindIsCacheable() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        int stored = 0;
        for (CoopCellPolicy.Kind kind : CoopCellPolicy.Kind.values()) {
            if (!CoopCellPolicy.travelsOverWire(kind)) {
                continue;
            }
            assertTrue(cache.accepts(kind), kind + " travels, so it may be cached");
            cache.putBytes(kind, "cell-" + kind, "part", new byte[]{1}, 1, T0);
            stored++;
        }
        assertEquals(stored, cache.size());
    }

    @Test
    void pruneDropsExpiredEntries() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put(MARKET, "old", "open_market", "X|1|1;", 1, T0);
        cache.put(MARKET, "new", "open_market", "Y|1|1;", 1, T0 + CoopCellSnapshotCache.TTL_MILLIS);

        int dropped = cache.prune(T0 + CoopCellSnapshotCache.TTL_MILLIS + 1L);

        assertEquals(1, dropped);
        assertEquals(1, cache.size());
        assertNotNull(cache.get(MARKET, "new", "open_market", T0 + CoopCellSnapshotCache.TTL_MILLIS));
    }
}
