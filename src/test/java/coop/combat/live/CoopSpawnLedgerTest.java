package coop.combat.live;

import coop.combat.live.CoopCombatNetCodec.ShipSpawn;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The client's spawn ledger, on its own: which frames it builds, which it drops, which it retries,
 * and which it asks the authority to replay.
 *
 * <p>The rules being pinned are the ones that decide whether a streamed enemy hull ever reaches the
 * arena: a spawn is created exactly once, a failed creation is retried on a backoff (and a state
 * sample for that same hull retries it at once), a hull the authority declared gone is never
 * resurrected by a replay, and a state sample for a hull with no spawn frame at all turns into one
 * throttled replay request instead of a permanent hole in the arena.
 */
class CoopSpawnLedgerTest {

    private static final String BATTLE = "battle-1";

    @Test
    void aNewSpawnIsCreatedAndItsReplayIsNotANewShip() {
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        ShipSpawn enemy = spawn(7, 1);

        assertEquals(CoopSpawnLedger.Decision.CREATE, ledger.accept(enemy, 1_000L));
        ledger.markCreated(7, 1_000L);

        assertEquals(CoopSpawnLedger.Decision.SKIP, ledger.accept(enemy, 2_000L),
                "a replayed frame for a live puppet must not create a second one");
        assertEquals(1, ledger.received(), "the frame was received once, the replay is a duplicate");
        assertEquals(1, ledger.duplicates());
        assertEquals(1, ledger.created());
        assertEquals(1, ledger.liveCount());
    }

    @Test
    void aSpawnTheEngineRefusedIsRetriedAfterItsBackoffAndNotBefore() {
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        ShipSpawn enemy = spawn(11, 1);
        ledger.accept(enemy, 1_000L);
        ledger.markFailed(11, "engine-refused-member", 1_000L);

        assertTrue(ledger.dueRetries(1_000L + CoopSpawnLedger.RETRY_FIRST_MILLIS - 1L).isEmpty(),
                "the backoff has not elapsed yet");
        List<ShipSpawn> due = ledger.dueRetries(1_000L + CoopSpawnLedger.RETRY_FIRST_MILLIS);
        assertEquals(1, due.size(), "the refused hull is retried once the delay is over");
        assertEquals(11, due.get(0).netId());

        // Second failure: the delay doubles, so the very next millisecond is still too early.
        ledger.markFailed(11, "engine-refused-member", 1_500L);
        assertTrue(ledger.dueRetries(1_500L + CoopSpawnLedger.RETRY_FIRST_MILLIS).isEmpty(),
                "the second retry waits twice as long");
        assertEquals(1, ledger.dueRetries(1_500L + 2L * CoopSpawnLedger.RETRY_FIRST_MILLIS).size());
        assertEquals(2, ledger.failedAttempts());
        assertEquals(1, ledger.pendingCount(), "a refused hull stays pending, not written off");
    }

    @Test
    void theBackoffDoublesFromTheFirstRetryAndStopsAtTheCap() {
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        ledger.accept(spawn(3, 1), 0L);
        ledger.markFailed(3, "member-null-and-variant-refused", 0L);
        assertEquals(CoopSpawnLedger.RETRY_FIRST_MILLIS, ledger.nextAttemptAtMillis(3),
                "the first retry is quick: most refusals are a transient engine state");

        long now = 0L;
        long[] delays = new long[5];
        for (int i = 0; i < delays.length; i++) {
            // Drive the real retry path: due -> attempt -> failed again.
            assertEquals(1, ledger.dueRetries(now + CoopSpawnLedger.RETRY_MAX_MILLIS).size());
            long failedAt = now + CoopSpawnLedger.RETRY_MAX_MILLIS;
            ledger.markFailed(3, "member-null-and-variant-refused", failedAt);
            delays[i] = ledger.nextAttemptAtMillis(3) - failedAt;
            now = failedAt;
        }
        assertEquals(CoopSpawnLedger.RETRY_FIRST_MILLIS * 2L, delays[0]);
        assertEquals(CoopSpawnLedger.RETRY_FIRST_MILLIS * 4L, delays[1]);
        assertEquals(CoopSpawnLedger.RETRY_FIRST_MILLIS * 8L, delays[2]);
        assertEquals(CoopSpawnLedger.RETRY_MAX_MILLIS, delays[3], "capped");
        assertEquals(CoopSpawnLedger.RETRY_MAX_MILLIS, delays[4], "and it stays capped");
        assertEquals(1, ledger.pendingCount(), "a hull that never builds stays pending, not lost");
    }

    @Test
    void aHullTheAuthorityDeclaredGoneIsNeverResurrectedByAReplay() {
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        ShipSpawn enemy = spawn(5, 1);
        ledger.accept(enemy, 1_000L);
        ledger.markCreated(5, 1_000L);
        ledger.markGone(5);

        assertEquals(CoopSpawnLedger.Decision.SKIP, ledger.accept(enemy, 2_000L),
                "a replay that arrives after the hull died must not put a wreck back in the arena");
        assertEquals(0, ledger.liveCount());
        assertEquals(1, ledger.goneCount(1), "the removal is booked against the enemy side");
        assertEquals(0, ledger.pendingCount(), "a gone hull is not pending either");
    }

    @Test
    void aDeathBeforeTheSpawnWasBuiltStillBlocksTheReplay() {
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        ShipSpawn enemy = spawn(9, 1);
        ledger.accept(enemy, 1_000L);
        ledger.markFailed(9, "fleet-manager-null", 1_000L);
        ledger.markGone(9);

        assertEquals(CoopSpawnLedger.Decision.SKIP, ledger.accept(enemy, 5_000L));
        assertTrue(ledger.dueRetries(9_999L).isEmpty(), "nothing to retry for a dead hull");
    }

    @Test
    void aStateSampleForARefusedHullRetriesItImmediately() {
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        ledger.accept(spawn(21, 1), 1_000L);
        ledger.markFailed(21, "engine-refused-member", 1_000L);
        assertTrue(ledger.dueRetries(1_100L).isEmpty(), "still inside the backoff");

        ledger.noteSampleForUnknown(21);

        assertEquals(1, ledger.dueRetries(1_100L).size(),
                "the authority says the hull exists right now: retry without waiting out the timer");
        assertEquals(0, ledger.unknownCount(),
                "a hull whose spawn frame we have is not a lost frame");
    }

    @Test
    void aStateSampleForAHullWeNeverHeardOfBecomesAReplayRequest() {
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        ledger.noteSampleForUnknown(42);
        ledger.noteSampleForUnknown(42);
        ledger.noteSampleForUnknown(43);

        assertEquals(2, ledger.unknownCount(), "distinct netIds, counted once each");
        assertEquals(3, ledger.statesForUnknownShips(), "every sample is counted");
        assertTrue(ledger.replayDue(10_000L));
        assertEquals("42,43", ledger.unknownSummary());
    }

    @Test
    void aStateSampleForAGoneHullAsksForNothing() {
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        ledger.accept(spawn(4, 1), 1_000L);
        ledger.markGone(4);
        ledger.noteSampleForUnknown(4);

        assertEquals(0, ledger.unknownCount(), "the hull's frame arrived and it is gone: no replay");
        assertFalse(ledger.replayDue(10_000L));
    }

    @Test
    void replaysAreThrottledAndCappedPerArena() {
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        ledger.noteSampleForUnknown(77);

        assertTrue(ledger.replayDue(5_000L), "the first request goes out at once");
        ledger.noteReplayRequested(5_000L);
        assertFalse(ledger.replayDue(5_000L + CoopSpawnLedger.REPLAY_INTERVAL_MILLIS - 1L),
                "a second request inside the cool-down would be a packet storm");
        assertTrue(ledger.replayDue(5_000L + CoopSpawnLedger.REPLAY_INTERVAL_MILLIS));

        long now = 5_000L;
        while (ledger.replaysRequested() < CoopSpawnLedger.MAX_REPLAYS_PER_ARENA) {
            now += CoopSpawnLedger.REPLAY_INTERVAL_MILLIS;
            assertTrue(ledger.replayDue(now));
            ledger.noteReplayRequested(now);
        }
        now += CoopSpawnLedger.REPLAY_INTERVAL_MILLIS * 10;
        assertFalse(ledger.replayDue(now),
                "after the cap a silent stream is a different bug, not another replay");
    }

    @Test
    void theHealthLineSplitsSpawnsAndStatesByOwner() {
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        // Two own hulls and one enemy hull, all created; one enemy hull refused.
        for (int netId : new int[]{1, 2}) {
            ledger.accept(spawn(netId, 0), 1_000L);
            ledger.markCreated(netId, 1_000L);
        }
        ledger.accept(spawn(3, 1), 1_000L);
        ledger.markCreated(3, 1_000L);
        ledger.accept(spawn(4, 1), 1_000L);
        ledger.markFailed(4, "engine-refused-member", 1_000L);
        ledger.noteStateApplied(0);
        ledger.noteStateApplied(1);
        ledger.noteStateApplied(1);
        ledger.markGone(3);

        String line = ledger.healthLine();
        assertTrue(line.contains("rx=4"), line);
        assertTrue(line.contains("created=3"), line);
        assertTrue(line.contains("pending=1"), line);
        assertTrue(line.contains("byOwner={0=own:2/2/0,1=enemy:2/1/1}"),
                "received/created/gone per owner: " + line);
        assertTrue(line.contains("states byOwner={0=own:"), line);
        assertTrue(line.contains("1=enemy:2"), line);
    }

    @Test
    void theFailureSummaryNamesOwnerHullAndReason() {
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        ledger.accept(spawn(8, 1), 1_000L);
        ledger.markFailed(8, "member-null-and-variant-refused", 1_000L);

        String summary = ledger.failureSummary();
        assertTrue(summary.contains("netId=8"), summary);
        assertTrue(summary.contains("owner=1"), summary);
        assertTrue(summary.contains("reason=member-null-and-variant-refused"), summary);
        assertTrue(ledger.healthLine().contains("pending=1"), "the health line agrees");
    }

    @Test
    void clearForgetsEverythingForTheNextArena() {
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        ledger.accept(spawn(1, 1), 0L);
        ledger.noteSampleForUnknown(99);
        ledger.clear();

        assertEquals(0, ledger.received());
        assertEquals(0, ledger.unknownCount());
        assertEquals(0, ledger.pendingCount());
        assertFalse(ledger.replayDue(1_000_000L));
        assertEquals(CoopSpawnLedger.Decision.CREATE, ledger.accept(spawn(1, 1), 0L),
                "a netId from the previous arena is new again");
    }

    @Test
    void oneFleetMemberNeverBecomesTwoPuppets() {
        // The client half of "one hull, one ship": the authority announcing the same hull under a
        // second netId is a duplicate deployment, and building both is how a joiner ends up with a
        // screen full of twins. The second frame is refused and counted.
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        ShipSpawn first = spawn(1, 0, "mem-7", "hammerhead");
        ShipSpawn twin = spawn(2, 0, "mem-7", "hammerhead");

        assertEquals(CoopSpawnLedger.Decision.CREATE, ledger.accept(first, 1_000L));
        ledger.markCreated(1, 1_000L);

        assertEquals(CoopSpawnLedger.Decision.SKIP, ledger.accept(twin, 1_500L),
                "the same fleet member under a new netId is a duplicate, not a new ship");
        assertEquals(1, ledger.duplicateHulls());
        assertEquals(1, ledger.received(), "and it is not counted as a received spawn");
        assertEquals(1, ledger.created());
        assertTrue(ledger.lastDuplicateHull().contains("member=mem-7"), ledger.lastDuplicateHull());
        assertTrue(ledger.healthLine().contains("duplicateHulls=1"), ledger.healthLine());
    }

    @Test
    void fightersAndModulesMayShareTheirParentsMemberId() {
        // A wing and every station section carry the parent's member id by design; refusing them
        // would empty the arena of fighters.
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        assertEquals(CoopSpawnLedger.Decision.CREATE,
                ledger.accept(spawn(1, 0, "mem-station", "battlestation"), 1_000L));
        assertEquals(CoopSpawnLedger.Decision.CREATE,
                ledger.accept(spawn(2, 0, "mem-station", "battlestation_gun", true, false), 1_000L),
                "a fighter wing shares the parent hull's member id");
        assertEquals(CoopSpawnLedger.Decision.CREATE,
                ledger.accept(spawn(3, 0, "mem-station", "battlestation_gun", false, true), 1_000L),
                "so does a station module");
        assertEquals(0, ledger.duplicateHulls());
    }

    @Test
    void anEmptyMemberIdIsNeverTreatedAsADuplicate() {
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        assertEquals(CoopSpawnLedger.Decision.CREATE, ledger.accept(spawn(1, 0, "", "hound"), 1_000L));
        assertEquals(CoopSpawnLedger.Decision.CREATE, ledger.accept(spawn(2, 0, "", "hound"), 1_000L),
                "a hull the engine never bound to a member cannot be deduped by member");
        assertEquals(0, ledger.duplicateHulls());
    }

    @Test
    void duplicateFramesAreSplitByWhereTheyCameFrom() {
        // The three questions a report asks about duplicates: was it the pre-seat buffer, was it this
        // client's own replay request coming back, or was it the same frame delivered twice.
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        ShipSpawn one = spawn(1, 1);

        ledger.setPreSeat(true);
        assertEquals(CoopSpawnLedger.Decision.CREATE, ledger.accept(one, 1_000L));
        ledger.markCreated(1, 1_000L);
        assertEquals(CoopSpawnLedger.Decision.SKIP, ledger.accept(one, 1_100L));
        assertEquals(1, ledger.dupesPreSeat(), "no seat yet: the session buffer is being applied");

        ledger.setPreSeat(false);
        ledger.accept(one, 1_200L);
        assertEquals(1, ledger.dupesRedeliver(), "seated, no replay asked for: a plain redelivery");

        ledger.noteSampleForUnknown(42);
        assertTrue(ledger.replayDue(2_000L));
        ledger.noteReplayRequested(2_000L);
        ledger.accept(one, 2_100L);
        assertEquals(1, ledger.dupesResync(), "inside the window of our own replay request");
        assertEquals(3, ledger.duplicates());

        String line = ledger.healthLine();
        assertTrue(line.contains("unique=1"), line);
        assertTrue(line.contains("dupesPreSeat=1"), line);
        assertTrue(line.contains("dupesResync=1"), line);
        assertTrue(line.contains("dupesRedeliver=1"), line);
    }

    @Test
    void aRefusedDuplicateIsNeverMistakenForALostSpawnFrame() {
        // Its state samples keep arriving for the whole battle. Counting those as "a hull I never got
        // a spawn for" made the client ask for a full replay every three seconds, and the replay only
        // re-delivers the same refused frame - 231 duplicate frames and six replays in one battle.
        CoopSpawnLedger ledger = new CoopSpawnLedger();
        ledger.accept(spawn(1, 0, "mem-7", "hammerhead"), 1_000L);
        ledger.markCreated(1, 1_000L);
        ledger.accept(spawn(2, 0, "mem-7", "hammerhead"), 1_100L);
        assertEquals(1, ledger.duplicateHulls());

        ledger.noteSampleForUnknown(2);
        ledger.noteSampleForUnknown(2);

        assertEquals(0, ledger.unknownCount(), "a refused duplicate is a known netId");
        assertFalse(ledger.replayDue(10_000L), "and it must never justify a replay");
        assertTrue(ledger.healthLine().contains("refusedDuplicates=1"), ledger.healthLine());
    }

    private static ShipSpawn spawn(int netId, int owner) {
        return spawn(netId, owner, "mem-" + netId, "hound", false, false);
    }

    private static ShipSpawn spawn(int netId, int owner, String memberId, String hullId) {
        return spawn(netId, owner, memberId, hullId, false, false);
    }

    private static ShipSpawn spawn(int netId, int owner, String memberId, String hullId,
                                   boolean fighter, boolean module) {
        return new ShipSpawn(BATTLE, netId, owner, owner == 0 ? "guest-1" : "", memberId,
                hullId, hullId + "_Standard", "Hound " + netId, 10, 10,
                List.of(), List.of(), List.of(), List.of(),
                100f, 200f, 0f, 0f, 0f, 2_000f, 2_500f, 0.7f, fighter, module, 0);
    }
}
