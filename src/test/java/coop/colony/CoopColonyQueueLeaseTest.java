package coop.colony;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.econ.Industry;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.econ.impl.ConstructionQueue;
import coop.testing.ApiProxies;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P8: the queue lease model, and the two places {@link CoopColonyManagement} uses it — the engine edge
 * where a queue is written ({@link CoopColonyManagement#applyQueue}) and the poll tick that records,
 * settles and rebuilds the leases.
 *
 * <p>The model half is pure and needs no engine at all. The wired half stands the market up as an
 * interface proxy, the same way {@code CoopColonyManagementTest} does, because the poll only ever
 * reads a handful of public getters off it.
 */
class CoopColonyQueueLeaseTest {

    private static final String MARKET = "market_planet_eos";
    private static final long TTL = CoopColonyQueueLease.DEFAULT_TTL_MILLIS;

    @BeforeEach
    void stubSettings() {
        Global.setSettings(ApiProxies.whiteSettings());
    }

    @AfterEach
    void clearGlobals() {
        Global.setSector(null);
        Global.setSettings(null);
    }

    // ---- Model: the clock -----------------------------------------------------------------------

    /**
     * The op from a client that dropped: nothing moves the market any more, so only the TTL ends it.
     * The boundary is half-open — still live one millisecond before, gone exactly at the deadline —
     * which is what makes "expires at now" mean expired rather than "some time in the next tick".
     */
    @Test
    void anExpiredOpIsDroppedAndReported() {
        CoopColonyQueueLease leases = new CoopColonyQueueLease();
        CoopColonyQueueLease.Entry entry = leases.enqueue(MARKET, item("mining", 60_000),
                "guest-player", 1_000L, "base-a");

        assertTrue(leases.expire(1_000L + TTL - 1L, TTL).isEmpty(), "one millisecond early is live");
        assertEquals(1, leases.size());

        List<CoopColonyQueueLease.Entry> dropped = leases.expire(1_000L + TTL, TTL);
        assertEquals(List.of(entry), dropped, "the record is returned, not just removed");
        assertEquals(0, leases.size(), "and it is gone from the table");
    }

    /** A record taken under a clock that then jumps back must not read as expired. */
    @Test
    void aClockThatRunsBackwardsDoesNotExpireTheOp() {
        CoopColonyQueueLease leases = new CoopColonyQueueLease();
        leases.enqueue(MARKET, item("mining", 1), "guest-player", 10_000L, "");

        assertTrue(leases.expire(9_000L, TTL).isEmpty());
        assertEquals(1, leases.size());
    }

    /** A non-positive TTL would expire everything on every tick; refused rather than obeyed. */
    @Test
    void expireRefusesANonPositiveTtl() {
        CoopColonyQueueLease leases = new CoopColonyQueueLease();

        assertThrows(IllegalArgumentException.class, () -> leases.expire(1_000L, 0L));
        assertThrows(IllegalArgumentException.class, () -> leases.expire(1_000L, -5L));
    }

    // ---- Model: the base ------------------------------------------------------------------------

    /**
     * The stale-base refusal. A lease names the state the op was queued on; an engine that has moved
     * off it may not apply the op again — that is the second application of one change.
     */
    @Test
    void aStaleBaseIsRefused() {
        CoopColonyQueueLease leases = new CoopColonyQueueLease();
        CoopColonyQueueLease.Entry entry = leases.enqueue(MARKET, item("mining", 1),
                "guest-player", 1_000L, "base-a");

        assertTrue(leases.accepts(entry, "base-a"), "the base it was queued on is still current");
        assertFalse(leases.accepts(entry, "base-b"), "the market moved; the op is not pending any more");
        assertFalse(leases.accepts(entry, ""), "an engine that cannot name its base cannot confirm it");
        assertFalse(leases.accepts(entry, null));
        assertFalse(leases.accepts(null, "base-a"), "no record is never acceptable");
    }

    /**
     * An op recorded with no base — a reconnect tick, or before any state was shared — is accepted:
     * there is nothing to compare it against, and refusing it would drop a change nobody re-sends. Its
     * TTL is what bounds it.
     */
    @Test
    void anOpWithNoBaseIsAccepted() {
        CoopColonyQueueLease leases = new CoopColonyQueueLease();
        CoopColonyQueueLease.Entry entry = leases.enqueue(MARKET, item("mining", 1),
                "guest-player", 1_000L, null);

        assertEquals("", entry.baseHash());
        assertTrue(leases.accepts(entry, "base-a"));
        assertTrue(leases.accepts(entry, ""));
    }

    // ---- Model: idempotency ---------------------------------------------------------------------

    /**
     * A duplicate enqueue is the same op, not a second build — and above all it must not push the
     * deadline out, or a replayed report would keep a departed client's op alive for ever.
     */
    @Test
    void aDuplicateEnqueueIsIdempotent() {
        CoopColonyQueueLease leases = new CoopColonyQueueLease();
        CoopColonyQueueLease.Entry first = leases.enqueue(MARKET, item("mining", 60_000),
                "guest-player", 1_000L, "base-a");
        CoopColonyQueueLease.Entry second = leases.enqueue(MARKET, item("mining", 60_000),
                "guest-player", 5_000L, "base-a");

        assertSame(first, second, "the sitting record is returned untouched");
        assertEquals(1, leases.size());
        assertEquals(1_000L, second.enqueuedAtMillis(), "the deadline is not extended by a replay");
        assertEquals("guest-player", second.ownerId());
    }

    /** A second player cannot take an op over by asking again, and a restated cost is ignored. */
    @Test
    void aDuplicateEnqueueFromAnotherOwnerDoesNotStealTheRecord() {
        CoopColonyQueueLease leases = new CoopColonyQueueLease();
        leases.enqueue(MARKET, item("mining", 60_000), "guest-player", 1_000L, "base-a");
        CoopColonyQueueLease.Entry other = leases.enqueue(MARKET, item("mining", 1),
                "host-player", 2_000L, "base-b");

        assertEquals("guest-player", other.ownerId());
        assertEquals(60_000, other.item().cost());
        assertEquals(1_000L, other.enqueuedAtMillis());
    }

    /** The same industry on another market is a different op. */
    @Test
    void opsAreKeyedByMarketAsWellAsIndustry() {
        CoopColonyQueueLease leases = new CoopColonyQueueLease();
        leases.enqueue(MARKET, item("mining", 1), "guest-player", 1_000L, "");
        leases.enqueue("market_planet_aurora", item("mining", 1), "guest-player", 1_000L, "");

        assertEquals(2, leases.size());
        assertEquals(1, leases.pendingFor(MARKET).size());
        assertEquals(1, leases.pendingFor("market_planet_aurora").size());
        assertNotNull(leases.find(MARKET, "mining"));
    }

    /** An op that left the queue — built, cancelled, removed — has nothing left to defend. */
    @Test
    void anOpThatLeftTheQueueIsForgotten() {
        CoopColonyQueueLease leases = new CoopColonyQueueLease();
        CoopColonyQueueLease.Entry mining = leases.enqueue(MARKET, item("mining", 1), "guest", 1L, "");
        leases.enqueue(MARKET, item("farming", 2), "guest", 1L, "");

        List<CoopColonyQueueLease.Entry> forgotten = leases.forgetMissing(MARKET,
                List.of(item("farming", 2)));

        assertEquals(List.of(mining), forgotten);
        assertEquals(1, leases.size());
        assertTrue(leases.find(MARKET, "mining") == null);
    }

    // ---- Model: reconnect -----------------------------------------------------------------------

    /**
     * The reconnect rule: the host's queue is canonical. An op the host never got goes and nothing may
     * re-send it; an op both sides hold keeps its provenance; a host entry this client never recorded
     * is adopted without a lease.
     */
    @Test
    void reconnectAdoptsTheHostQueue() {
        CoopColonyQueueLease leases = new CoopColonyQueueLease();
        CoopColonyQueueLease.Entry mining = leases.enqueue(MARKET, item("mining", 60_000),
                "guest-player", 1_000L, "base-a");
        CoopColonyQueueLease.Entry farming = leases.enqueue(MARKET, item("farming", 30_000),
                "guest-player", 1_000L, "base-a");

        CoopColonyQueueLease.Rebuild rebuilt = leases.rebuildAfterReconnect(MARKET,
                List.of(item("spaceport", 50_000), item("mining", 60_000)));

        assertEquals(List.of(item("spaceport", 50_000), item("mining", 60_000)), rebuilt.queue());
        assertEquals(List.of(mining), rebuilt.keep(), "kept with its owner, deadline and base");
        assertEquals(List.of(farming), rebuilt.drop(), "never applied on the host, so never re-sent");
        assertEquals(List.of(item("spaceport", 50_000)), rebuilt.adopt(), "the host's own op");
        assertFalse(rebuilt.isUnchanged());
        assertEquals(List.of(mining), leases.pendingFor(MARKET), "the table is left holding the keep set");
    }

    /** A host queue that names one industry twice is one op, not two builds. */
    @Test
    void aHostQueueNamingOneOpTwiceIsOneOp() {
        CoopColonyQueueLease leases = new CoopColonyQueueLease();

        CoopColonyQueueLease.Rebuild rebuilt = leases.rebuildAfterReconnect(MARKET,
                List.of(item("mining", 60_000), item("mining", 1), item("farming", 2)));

        assertEquals(List.of(item("mining", 60_000), item("farming", 2)), rebuilt.queue(),
                "first occurrence wins");
        assertEquals(2, rebuilt.adopt().size());
    }

    /** An empty host queue drops everything this client had pending there, and says nothing changed. */
    @Test
    void aReconnectToAnEmptyHostQueueDropsEveryOp() {
        CoopColonyQueueLease leases = new CoopColonyQueueLease();
        leases.enqueue(MARKET, item("mining", 1), "guest", 1L, "");
        leases.enqueue("market_planet_aurora", item("farming", 2), "guest", 1L, "");

        CoopColonyQueueLease.Rebuild rebuilt = leases.rebuildAfterReconnect(MARKET, List.of());

        assertEquals(1, rebuilt.drop().size());
        assertTrue(rebuilt.keep().isEmpty());
        assertTrue(rebuilt.adopt().isEmpty());
        assertEquals(1, leases.size(), "only this market's records moved");
    }

    /** A rebuild that finds exactly what the guest already held is a no-op. */
    @Test
    void aRebuildAgainstTheSameQueueChangesNothing() {
        CoopColonyQueueLease leases = new CoopColonyQueueLease();
        leases.enqueue(MARKET, item("mining", 1), "guest", 1L, "");

        CoopColonyQueueLease.Rebuild rebuilt = leases.rebuildAfterReconnect(MARKET, List.of(item("mining", 1)));

        assertTrue(rebuilt.isUnchanged());
        assertEquals(1, rebuilt.keep().size());
    }

    /** A restated cost on the host's side is adopted into the record; it is the canonical copy. */
    @Test
    void aRebuildAdoptsTheHostsRestatedCost() {
        CoopColonyQueueLease leases = new CoopColonyQueueLease();
        leases.enqueue(MARKET, item("mining", 60_000), "guest", 1L, "base-a");

        CoopColonyQueueLease.Rebuild rebuilt = leases.rebuildAfterReconnect(MARKET, List.of(item("mining", 1)));

        assertEquals(1, rebuilt.keep().get(0).item().cost());
        assertEquals(1, leases.find(MARKET, "mining").item().cost());
        assertEquals("guest", leases.find(MARKET, "mining").ownerId(), "provenance survives");
    }

    /** An entry needs a market and an op; a missing owner is recorded as unknown, not refused. */
    @Test
    void anEntryNeedsAMarketAndAnOp() {
        CoopColonyQueueLease leases = new CoopColonyQueueLease();

        assertThrows(NullPointerException.class,
                () -> leases.enqueue(null, item("mining", 1), "guest", 1L, ""));
        assertThrows(IllegalArgumentException.class,
                () -> leases.enqueue(" ", item("mining", 1), "guest", 1L, ""));
        assertThrows(NullPointerException.class,
                () -> leases.enqueue(MARKET, null, "guest", 1L, ""));

        CoopColonyQueueLease.Entry anon = leases.enqueue(MARKET, item("mining", 1), "", 1L, "");
        assertEquals(CoopColonyQueueLease.UNKNOWN_OWNER, anon.ownerId());
    }

    // ---- Wired: the engine edge ------------------------------------------------------------------

    /**
     * The double-apply the engine edge exists to stop: {@code ConstructionQueue.addToEnd} appends
     * unconditionally, so the same op twice in one report builds twice. One entry per industry.
     */
    @Test
    void applyQueueWritesOneEntryPerIndustry() {
        FakeMarket market = new FakeMarket(MARKET);

        CoopColonyManagement.applyQueue(market.proxy(), List.of(
                item("mining", 60_000), item("mining", 60_000), item("farming", 30_000)));

        assertEquals(List.of("mining", "farming"), market.queueIds());
    }

    /**
     * A queued op that already landed — the industry is on the market — must not be queued a second
     * time. That is what a replayed report or a founding event that lost its dedup across a session
     * boundary looks like by the time it reaches the engine.
     */
    @Test
    void applyQueueDoesNotReQueueAnIndustryTheMarketAlreadyHas() {
        FakeMarket market = new FakeMarket(MARKET);
        market.addIndustry("spaceport");

        CoopColonyManagement.applyQueue(market.proxy(),
                List.of(item("spaceport", 50_000), item("mining", 60_000)));

        assertEquals(List.of("mining"), market.queueIds());
        assertEquals(1, market.addIndustryCalls, "nothing was added to the industry list either");
    }

    /** The filter is stable: applying the same report twice writes the same queue once. */
    @Test
    void applyQueueIsIdempotentAcrossReapplications() {
        FakeMarket market = new FakeMarket(MARKET);
        List<CoopColonyManagement.QueueItem> queue =
                List.of(item("mining", 60_000), item("farming", 30_000));

        CoopColonyManagement.applyQueue(market.proxy(), queue);
        CoopColonyManagement.applyQueue(market.proxy(), queue);

        assertEquals(List.of("mining", "farming"), market.queueIds());
    }

    /** A report that clears the queue still clears it: the filter only ever removes wanted entries. */
    @Test
    void applyQueueStillClears() {
        FakeMarket market = new FakeMarket(MARKET);
        market.queue.addToEnd("mining", 60_000);

        CoopColonyManagement.applyQueue(market.proxy(), List.of());

        assertTrue(market.queueIds().isEmpty());
    }

    // ---- Wired: the poll tick --------------------------------------------------------------------

    /**
     * A queue entry that appears between ticks is a local op: it is recorded with its author, the
     * tick's clock and the base the edit started from — the same base the outbound report names.
     */
    @Test
    void thePollRecordsALocalEnqueueAgainstItsBase() {
        FakeMarket market = new FakeMarket(MARKET);
        CoopColonyManagement.Poll poll = new CoopColonyManagement.Poll();
        CoopColonyManagement.State before = CoopColonyManagement.capture(
                CoopColonyManagement.BASELINE_REPORT_ID, "guest-player", market.proxy());

        poll.poll("guest-player", List.of(market.proxy()), false, 1_000L);
        assertEquals(0, poll.queueLeaseCount(), "a baseline tick does not invent ops");

        market.queue.addToEnd("mining", 60_000);
        List<CoopColonyManagement.State> reports =
                poll.poll("guest-player", List.of(market.proxy()), false, 2_000L);

        assertEquals(1, reports.size());
        CoopColonyQueueLease.Entry entry = poll.queueLeases().find(MARKET, "mining");
        assertNotNull(entry, "the op is now leased");
        assertEquals("guest-player", entry.ownerId());
        assertEquals(2_000L, entry.enqueuedAtMillis());
        assertEquals(before.stableContentFingerprint(), entry.baseHash(),
                "the base is the state the edit started from");
        assertEquals(entry.baseHash(), reports.get(0).baseContentHash(),
                "which is exactly what the report carries as its base");
    }

    /**
     * The healthy end of an op: it shipped, the market now hashes differently, and one tick later the
     * lease is settled instead of lingering as a pending change.
     */
    @Test
    void aRecordedOpIsSettledOnceTheBaseMoves() {
        FakeMarket market = new FakeMarket(MARKET);
        CoopColonyManagement.Poll poll = new CoopColonyManagement.Poll();
        poll.poll("guest-player", List.of(market.proxy()), false, 1_000L);
        market.queue.addToEnd("mining", 60_000);
        poll.poll("guest-player", List.of(market.proxy()), false, 2_000L);
        assertEquals(1, poll.queueLeaseCount());

        poll.poll("guest-player", List.of(market.proxy()), false, 3_000L);

        assertEquals(0, poll.queueLeaseCount(), "the op landed; there is nothing left to defend");
    }

    /**
     * A duplicate sighting across ticks does not re-lease the op — the record keeps its original
     * deadline, so a replayed report cannot keep a departed client's op alive.
     */
    @Test
    void aSecondTickDoesNotRestartTheClock() {
        FakeMarket market = new FakeMarket(MARKET);
        CoopColonyManagement.Poll poll = new CoopColonyManagement.Poll();
        poll.poll("guest-player", List.of(market.proxy()), false, 1_000L);
        market.queue.addToEnd("mining", 60_000);
        poll.poll("guest-player", List.of(market.proxy()), false, 2_000L);
        CoopColonyQueueLease.Entry first = poll.queueLeases().find(MARKET, "mining");

        // The peer's report for the same queue, applied and marked synced: same op, seen again.
        poll.markSynced(new CoopColonyManagement.State("host-player:poll:9", MARKET, "host-player",
                false, false, false, false, List.of(), List.of(item("mining", 60_000))));

        assertEquals(first, poll.queueLeases().find(MARKET, "mining"), "same record, same deadline");
    }

    /**
     * The reconnect: the host's first state is canonical. An op the guest queued while the channel was
     * down that the host does not have is dropped — never applied there, so never re-sent — and the
     * host's own entries are adopted.
     */
    @Test
    void aReconnectRebuildsTheLedgerAgainstTheHostQueue() {
        FakeMarket market = new FakeMarket(MARKET);
        CoopColonyManagement.Poll poll = new CoopColonyManagement.Poll();
        poll.poll("guest-player", List.of(market.proxy()), false, 1_000L);
        market.queue.addToEnd("farming", 30_000);
        poll.poll("guest-player", List.of(market.proxy()), false, 2_000L);
        assertEquals(1, poll.queueLeaseCount());

        // The channel drops and comes back: the poll re-arms, the local record survives it.
        poll.armBaseline();
        assertEquals(1, poll.queueLeaseCount(), "a local record is not a claim about the peer");

        // The host's baseline arrives without the op: it never got there.
        poll.markSynced(new CoopColonyManagement.State("host-player:poll:1", MARKET, "host-player",
                false, false, false, false, List.of(), List.of(item("spaceport", 50_000))));

        assertEquals(0, poll.queueLeaseCount(), "the op the host never had is dropped");
    }

    /** The same reconnect, this time with the host holding the op: it is kept, not re-recorded. */
    @Test
    void aReconnectKeepsTheOpTheHostAlsoHas() {
        FakeMarket market = new FakeMarket(MARKET);
        CoopColonyManagement.Poll poll = new CoopColonyManagement.Poll();
        poll.poll("guest-player", List.of(market.proxy()), false, 1_000L);
        market.queue.addToEnd("mining", 60_000);
        poll.poll("guest-player", List.of(market.proxy()), false, 2_000L);
        CoopColonyQueueLease.Entry entry = poll.queueLeases().find(MARKET, "mining");
        poll.armBaseline();

        CoopColonyQueueLease.Rebuild rebuilt = poll.adoptHostQueue(MARKET,
                List.of(item("spaceport", 50_000), item("mining", 60_000)));

        assertEquals(List.of(entry), rebuilt.keep());
        assertEquals(List.of(item("spaceport", 50_000)), rebuilt.adopt());
        assertTrue(rebuilt.drop().isEmpty());
        assertEquals(entry, poll.queueLeases().find(MARKET, "mining"));
    }

    /** A session teardown forgets everything; an op from the last session is not this one's. */
    @Test
    void resetForgetsEveryLease() {
        FakeMarket market = new FakeMarket(MARKET);
        CoopColonyManagement.Poll poll = new CoopColonyManagement.Poll();
        poll.poll("guest-player", List.of(market.proxy()), false, 1_000L);
        market.queue.addToEnd("mining", 60_000);
        poll.poll("guest-player", List.of(market.proxy()), false, 2_000L);
        assertEquals(1, poll.queueLeaseCount());

        poll.reset();

        assertEquals(0, poll.queueLeaseCount());
    }

    // ---- Fixtures --------------------------------------------------------------------------------

    private static CoopColonyManagement.QueueItem item(String industryId, int cost) {
        return new CoopColonyManagement.QueueItem(industryId, cost);
    }

    /**
     * Only the surface the poll, the capture and the queue apply touch. No {@code Industry} proxy is
     * ever built (the industry list answers with whatever {@link #addIndustry} put there), so this does
     * not need the {@code MarketCMD.RaidDangerLevel} settings stub the older colony tests carry.
     */
    private static final class FakeMarket {
        private final String id;
        private final ConstructionQueue queue = new ConstructionQueue();
        private final Set<String> industries = new LinkedHashSet<>();
        private int addIndustryCalls;
        private MarketAPI cached;

        private FakeMarket(String id) {
            this.id = id;
        }

        private void addIndustry(String industryId) {
            if (industries.add(industryId)) {
                addIndustryCalls++;
            }
        }

        private List<String> queueIds() {
            List<String> ids = new ArrayList<>();
            for (ConstructionQueue.ConstructionQueueItem item : queue.getItems()) {
                ids.add(item.id);
            }
            return ids;
        }

        private MarketAPI proxy() {
            if (cached != null) {
                return cached;
            }
            cached = (MarketAPI) Proxy.newProxyInstance(
                    MarketAPI.class.getClassLoader(),
                    new Class<?>[]{MarketAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getId" -> id;
                        case "isPlayerOwned" -> true;
                        case "isPlanetConditionMarketOnly" -> false;
                        case "getConstructionQueue" -> queue;
                        case "getIndustries" -> List.<Industry>of();
                        case "hasIndustry" -> industries.contains((String) args[0]);
                        case "getIndustry" -> null;
                        case "toString" -> "Market[" + id + "]";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
            return cached;
        }
    }
}
