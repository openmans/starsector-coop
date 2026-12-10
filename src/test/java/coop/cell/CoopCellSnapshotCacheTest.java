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
 * rules that matter are expiry, bounding, "one market's cache never leaks into another's", and - P0 -
 * that a LOCAL kind is refused because it has no canonical value anybody else could hand back.
 */
class CoopCellSnapshotCacheTest {

    private static final long T0 = 5_000_000L;

    /** Market stock is GLOBAL; the production market path files it under this kind too. */
    private static final CoopCellPolicy.Kind MARKET = CoopCellPolicy.Kind.COLONY_CHANGE;

    @Test
    void whatASnapshotAppliedComesBackOnReEntry() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put(MARKET, "eochu_bres", "open_market", "COMMODITY|1|2;", 2, T0);

        CoopCellSnapshotCache.Entry entry =
                cache.get(MARKET, "eochu_bres", "open_market", T0 + 1_000L);

        assertNotNull(entry);
        assertEquals("COMMODITY|1|2;", entry.stock());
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
        assertEquals(CoopCellSnapshotCache.CAPACITY, cache.size(), "a long campaign visits many markets");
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

    // ---- P0: the policy is load-bearing here ------------------------------------------------

    @Test
    void aLocalKindIsRefused() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();

        cache.put(CoopCellPolicy.Kind.OWN_SCREEN, "eochu_bres", "open_market", "X|1|1;", 1, T0);

        assertEquals(0, cache.size(),
                "a LOCAL kind never crosses the wire, so there is no canonical state to cache");
        assertNull(cache.get(CoopCellPolicy.Kind.OWN_SCREEN, "eochu_bres", "open_market", T0));
        assertFalse(cache.has(CoopCellPolicy.Kind.OWN_SCREEN, "eochu_bres", T0));
        assertTrue(cache.all(CoopCellPolicy.Kind.OWN_SCREEN, "eochu_bres", T0).isEmpty());
    }

    @Test
    void everyLocalKindIsRefused() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        int local = 0;
        for (CoopCellPolicy.Kind kind : CoopCellPolicy.Kind.values()) {
            if (CoopCellPolicy.travelsOverWire(kind)) {
                assertTrue(cache.accepts(kind), kind + ": accepts() must mirror the policy");
                continue;
            }
            local++;
            assertFalse(cache.accepts(kind), kind + " is LOCAL and must not be accepted");
            cache.put(kind, "eochu_bres", "open_market", "X|1|1;", 1, T0);
            assertNull(cache.get(kind, "eochu_bres", "open_market", T0), kind + " must be refused");
        }
        assertTrue(local > 0, "the policy has LOCAL kinds, so the refusal path is reachable");
        assertEquals(0, cache.size(), "not one LOCAL kind reached the store");
    }

    @Test
    void everySharedKindIsCacheable() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        int shared = 0;
        for (CoopCellPolicy.Kind kind : CoopCellPolicy.Kind.values()) {
            if (!CoopCellPolicy.travelsOverWire(kind)) {
                continue;
            }
            shared++;
            cache.put(kind, "eochu_bres", "open_market", "X|" + shared + "|1;", 1, T0);
            assertNotNull(cache.get(kind, "eochu_bres", "open_market", T0),
                    kind + " is shared state and must be cacheable");
        }
        assertEquals(shared, cache.size());
        assertTrue(shared > 0);
    }

    @Test
    void oneKindDoesNotOverwriteAnother() {
        CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        cache.put(MARKET, "eochu_bres", "open_market", "COLONY|1|1;", 1, T0);
        cache.put(CoopCellPolicy.Kind.NPC_FLEETS, "eochu_bres", "open_market", "FLEETS|1|1;", 1, T0);

        assertEquals("COLONY|1|1;", cache.get(MARKET, "eochu_bres", "open_market", T0).stock());
        assertEquals("FLEETS|1|1;", cache.get(CoopCellPolicy.Kind.NPC_FLEETS, "eochu_bres",
                "open_market", T0).stock());
        assertEquals(1, cache.all(MARKET, "eochu_bres", T0).size(),
                "all() reports one kind only, not every entry of that market");
        assertEquals(2, cache.size());
    }
}
