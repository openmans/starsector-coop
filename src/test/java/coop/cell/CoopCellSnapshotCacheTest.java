package coop.cell;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P9: the cached canonical state of a cell is a head start on re-entry, never a source of truth. The
 * rules that matter are expiry, bounding and "one market's cache never leaks into another's".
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
}
