package coop.combat.live;

import coop.combat.live.CoopCombatNetCodec.ShipSpawn;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The client's ledger of every {@code COMBAT_SPAWN} it has been told about, and of the hulls it has
 * actually managed to put in the arena.
 *
 * <p>Why this exists: a spawn frame is announced exactly <em>once</em> by the authority, and the
 * client's creation path has four ways to fail without saying anything - a null fleet manager, a
 * variant the client cannot build, a {@code null} from {@code spawnFleetMember}, and an engine that
 * refuses the call with an exception. Every one of them used to end with the hull silently absent
 * for the whole battle (the "my partner's enemies never appear / stand in one place" report). The
 * authority keeps no per-ship heartbeat that could tell it a client is missing a hull, and the state
 * stream that follows is simply dropped for a netId the client does not know - so the loss was
 * permanent and invisible.
 *
 * <p>This class is the fix's pure half: it remembers every spawn frame, retries the ones that failed
 * (with backoff, so a hull the client genuinely cannot build costs a few engine calls a second
 * instead of one per frame), refuses to resurrect a hull the authority already declared dead or
 * gone, and remembers state samples that arrive for netIds it has never heard of - the signal that
 * the spawn frame itself was lost, which only a replay from the authority can repair.
 *
 * <p>No engine, no clock of its own, no I/O: every method takes {@code nowMillis} so the whole
 * decision table is unit-testable. See {@code CoopSpawnLedgerTest}.
 */
public final class CoopSpawnLedger {

    /** What the client must do with a spawn frame. */
    public enum Decision {
        /** Build the puppet now. */
        CREATE,
        /** Already live, already gone, or waiting out a retry delay: leave the engine alone. */
        SKIP
    }

    /** First retry after a failed creation. Short: most failures are a transient engine state. */
    static final long RETRY_FIRST_MILLIS = 250L;
    /** Ceiling for the backoff, so a hull that can never be built is not retried every frame. */
    static final long RETRY_MAX_MILLIS = 2_000L;
    /** How often the client may ask the authority to replay its spawns. */
    static final long REPLAY_INTERVAL_MILLIS = 3_000L;
    /** Hard cap per arena: after this many replays a silent stream is a different bug. */
    static final int MAX_REPLAYS_PER_ARENA = 6;
    /** NetIds printed in one line; the rest are summarised as a count. */
    private static final int MAX_LISTED_IDS = 12;

    private static final class Entry {
        final ShipSpawn spawn;
        int attempts;
        long nextAttemptAtMillis;
        boolean live;
        boolean gone;
        String lastReason = "";

        Entry(ShipSpawn spawn) {
            this.spawn = spawn;
        }
    }

    private final Map<Integer, Entry> entries = new LinkedHashMap<>();
    /** netIds the state stream talks about but this client has no spawn frame for. */
    private final Set<Integer> unknownNetIds = new LinkedHashSet<>();
    /**
     * Member id -> the netId this client already built for it. The second half of "one hull, one
     * puppet" (0.5.2): a spawn frame is normally announced once per netId, but the authority can
     * announce the <em>same fleet member</em> twice under two netIds — that is what a duplicate
     * deployment looks like from here, and building both is how a joiner ends up flying a screen
     * with two of every ship. Fighters and station modules are exempt: their member ids are shared
     * with the parent by design.
     */
    private final Map<String, Integer> netIdByMemberId = new LinkedHashMap<>();
    /**
     * NetIds refused because this arena already has their fleet member. Their state samples keep
     * arriving, and counting those as "hulls I never got a spawn for" used to make the client ask
     * for a full spawn replay every three seconds — a replay that re-delivers the refused frames,
     * which are refused again. That loop is 231 duplicate frames and six replays in one battle, and
     * it never resolves anything: a refused duplicate is a known netId, not a lost frame.
     */
    private final Set<Integer> refusedDuplicateNetIds = new LinkedHashSet<>();

    private int received;
    private int duplicates;
    private int duplicateHulls;
    /** Duplicate frames that arrived before this client had a seat (buffer re-applied on upgrade). */
    private int dupesPreSeat;
    /** Duplicate frames that arrived inside a spawn-replay window the client itself asked for. */
    private int dupesResync;
    /** Duplicate frames that are neither: the same netId delivered again on its own. */
    private int dupesRedeliver;
    /** True while this arena has no pilot seat yet: frames are buffered by the session, not applied. */
    private boolean preSeat;
    private String lastDuplicateHull = "";
    private int created;
    private int failedAttempts;
    private int replaysRequested;
    private long nextReplayAtMillis;
    private boolean replayRequestedOnce;

    private final Map<Integer, Integer> receivedByOwner = new LinkedHashMap<>();
    private final Map<Integer, Integer> createdByOwner = new LinkedHashMap<>();
    private final Map<Integer, Integer> goneByOwner = new LinkedHashMap<>();
    /** States accepted for a live puppet, split by the owner the spawn frame declared. */
    private final Map<Integer, Integer> statesByOwner = new LinkedHashMap<>();
    private int statesForUnknownShips;

    /**
     * Records one spawn frame and answers what to do with it. A frame for a netId that is already
     * live (a replay) or already gone (a hull that died before the replay arrived) is a duplicate,
     * not a new ship: re-creating either would double the arena or resurrect a wreck.
     */
    public Decision accept(ShipSpawn spawn, long nowMillis) {
        if (spawn == null) {
            return Decision.SKIP;
        }
        Entry existing = entries.get(spawn.netId());
        if (existing != null) {
            duplicates++;
            classifyDuplicate(nowMillis);
            if (existing.live || existing.gone) {
                return Decision.SKIP;
            }
            // A retry that is still waiting out its delay: this replay counts as an attempt too.
            if (nowMillis < existing.nextAttemptAtMillis) {
                return Decision.SKIP;
            }
            existing.attempts++;
            return Decision.CREATE;
        }
        // A different netId for a hull this arena already has is a duplicate deployment, not a new
        // ship: two puppets of one fleet member is what the player sees as "my fleet is here twice".
        // Refused here as well as on the authority, because the invariant has to hold on both sides.
        if (!spawn.fighter() && !spawn.module() && !spawn.fleetMemberId().isEmpty()) {
            Integer already = netIdByMemberId.get(spawn.fleetMemberId());
            if (already != null && already != spawn.netId()) {
                duplicateHulls++;
                refusedDuplicateNetIds.add(spawn.netId());
                lastDuplicateHull = "member=" + spawn.fleetMemberId()
                        + " hull=" + spawn.hullId()
                        + " netIds=" + already + "," + spawn.netId();
                return Decision.SKIP;
            }
        }
        Entry entry = new Entry(spawn);
        entry.attempts = 1;
        entries.put(spawn.netId(), entry);
        if (!spawn.fleetMemberId().isEmpty()) {
            netIdByMemberId.putIfAbsent(spawn.fleetMemberId(), spawn.netId());
        }
        received++;
        count(receivedByOwner, spawn.owner(), 1);
        return Decision.CREATE;
    }

    /**
     * Holds a frame that cannot be built yet - a station module waiting for its parent's frame - for
     * {@code untilMillis}. The entry stays in the ledger (received, not live), but the retry path
     * leaves it alone until the hold runs out: without this, {@link #dueRetries} would treat the
     * fresh entry as immediately due and build the module as a standalone hull on the same frame the
     * client decided to wait for its parent.
     */
    public void defer(int netId, long untilMillis) {
        Entry entry = entries.get(netId);
        if (entry == null || entry.live || entry.gone) {
            return;
        }
        entry.nextAttemptAtMillis = Math.max(entry.nextAttemptAtMillis, untilMillis);
    }

    /** The puppet exists in the arena now. */
    public void markCreated(int netId, long nowMillis) {
        Entry entry = entries.get(netId);
        if (entry == null || entry.live) {
            return;
        }
        entry.live = true;
        entry.gone = false;
        entry.lastReason = "";
        entry.nextAttemptAtMillis = 0L;
        created++;
        count(createdByOwner, entry.spawn.owner(), 1);
        unknownNetIds.remove(netId);
    }

    /**
     * The creation attempt failed. The hull stays in the ledger and is retried after a backoff that
     * doubles per attempt, capped at {@link #RETRY_MAX_MILLIS}.
     */
    public void markFailed(int netId, String reason, long nowMillis) {
        Entry entry = entries.get(netId);
        if (entry == null || entry.live || entry.gone) {
            return;
        }
        failedAttempts++;
        entry.lastReason = reason == null ? "" : reason;
        long delay = RETRY_FIRST_MILLIS << Math.min(4, Math.max(0, entry.attempts - 1));
        entry.nextAttemptAtMillis = nowMillis + Math.min(RETRY_MAX_MILLIS, delay);
    }

    /** The authority said this hull died, hulked, retreated or left: it must never come back. */
    public void markGone(int netId) {
        Entry entry = entries.get(netId);
        if (entry == null) {
            return;
        }
        if (!entry.gone) {
            count(goneByOwner, entry.spawn.owner(), 1);
        }
        entry.gone = true;
        entry.live = false;
        unknownNetIds.remove(netId);
    }

    /**
     * A state sample arrived for a netId this client has no puppet for. Two very different cases:
     * a spawn frame we received but could not build (retry it right away), and a spawn frame we
     * never received at all (only the authority can fix that - it becomes a replay request).
     */
    public void noteSampleForUnknown(int netId) {
        Entry entry = entries.get(netId);
        if (entry != null) {
            if (!entry.live && !entry.gone) {
                // Stop sitting out the backoff: the authority says this hull exists right now.
                entry.nextAttemptAtMillis = 0L;
            }
            return;
        }
        if (refusedDuplicateNetIds.contains(netId)) {
            // A hull this arena deliberately refused as a second copy of one it already has. Its
            // samples are expected and prove nothing missing: asking for a replay over them only
            // re-delivers the same refused frames.
            return;
        }
        unknownNetIds.add(netId);
        statesForUnknownShips++;
    }

    /**
     * Splits one duplicate frame by where it came from, which is the question a report asks: a
     * duplicate before the seat is the session buffer being applied, one inside a replay window is
     * this client's own resync request coming back, and anything else is a frame delivered twice on
     * its own. See {@link #healthLine()}.
     */
    private void classifyDuplicate(long nowMillis) {
        if (preSeat) {
            dupesPreSeat++;
        } else if (replayInFlight(nowMillis)) {
            dupesResync++;
        } else {
            dupesRedeliver++;
        }
    }

    /** True while the client's own replay request is still expected to be in flight. */
    private boolean replayInFlight(long nowMillis) {
        return replayRequestedOnce && nowMillis < nextReplayAtMillis;
    }

    /** The arena has a pilot seat now / does not have one yet: it decides the duplicate split. */
    public void setPreSeat(boolean preSeat) {
        this.preSeat = preSeat;
    }

    /** States accepted for a live puppet, by the owner its spawn frame declared. */
    public void noteStateApplied(int owner) {
        count(statesByOwner, owner, 1);
    }

    /** Spawns that failed earlier and whose backoff has elapsed. */
    public List<ShipSpawn> dueRetries(long nowMillis) {
        List<ShipSpawn> due = new ArrayList<>();
        for (Entry entry : entries.values()) {
            if (entry.live || entry.gone || entry.attempts == 0) {
                continue;
            }
            if (nowMillis >= entry.nextAttemptAtMillis) {
                entry.attempts++;
                due.add(entry.spawn);
            }
        }
        return due;
    }

    /**
     * Whether to ask the authority to replay every spawn. Only unknown netIds justify it (a hull the
     * client cannot build is not a lost frame), and only a few times per arena: a replay is cheap,
     * but a client that keeps asking is a bug the log has to show, not hide behind a packet storm.
     */
    public boolean replayDue(long nowMillis) {
        if (unknownNetIds.isEmpty() || replaysRequested >= MAX_REPLAYS_PER_ARENA) {
            return false;
        }
        return !replayRequestedOnce || nowMillis >= nextReplayAtMillis;
    }

    /** Records that the replay request went out, and starts the cool-down. */
    public void noteReplayRequested(long nowMillis) {
        replaysRequested++;
        replayRequestedOnce = true;
        nextReplayAtMillis = nowMillis + REPLAY_INTERVAL_MILLIS;
    }

    public boolean hasLivePuppet(int netId) {
        Entry entry = entries.get(netId);
        return entry != null && entry.live && !entry.gone;
    }

    /**
     * Fleet members this arena currently has a live puppet for. A hull whose puppet died or left is
     * not live any more, but it is still remembered as gone - that is what keeps a replay from
     * resurrecting it. Exposed for the reinforcement trigger, which must not offer a hull that is
     * already in the fight.
     */
    public Set<String> liveMemberIds() {
        Set<String> out = new LinkedHashSet<>();
        for (Entry entry : entries.values()) {
            if (entry.live && !entry.gone && !entry.spawn.fleetMemberId().isEmpty()) {
                out.add(entry.spawn.fleetMemberId());
            }
        }
        return out;
    }

    /**
     * The spawn frames of every hull this arena still holds, for the reinforcement roster: the
     * stream names authority mirror ids, so the hull id and ship name are what let the client
     * recognise its own campaign hull among them.
     */
    public List<ShipSpawn> liveSpawns() {
        List<ShipSpawn> out = new ArrayList<>();
        for (Entry entry : entries.values()) {
            if (entry.live && !entry.gone && entry.spawn != null) {
                out.add(entry.spawn);
            }
        }
        return out;
    }

    /** When the next retry for this hull is due, or 0 when there is nothing to retry. */
    long nextAttemptAtMillis(int netId) {
        Entry entry = entries.get(netId);
        return entry == null || entry.live || entry.gone ? 0L : entry.nextAttemptAtMillis;
    }

    /** How many creation attempts this hull has had (the frame that arrived counts as the first). */
    int attempts(int netId) {
        Entry entry = entries.get(netId);
        return entry == null ? 0 : entry.attempts;
    }

    /** Hulls lost to the battle, per owner: the number that should match the removals on the wire. */
    public int goneCount(int owner) {
        Integer count = goneByOwner.get(owner);
        return count == null ? 0 : count;
    }

    public int received() {
        return received;
    }

    public int created() {
        return created;
    }

    public int duplicates() {
        return duplicates;
    }

    /** Duplicate frames received before this arena had a seat: the session buffer being re-applied. */
    public int dupesPreSeat() {
        return dupesPreSeat;
    }

    /** Duplicate frames received inside a replay window this client asked for. */
    public int dupesResync() {
        return dupesResync;
    }

    /** Duplicate frames that are neither: the same netId delivered again on its own. */
    public int dupesRedeliver() {
        return dupesRedeliver;
    }

    /**
     * Spawn frames refused because this arena already has that fleet member under another netId.
     * Non-zero means the authority announced a hull twice — a duplicate deployment — and every one
     * of them was a second copy of a ship the player would otherwise have seen twice.
     */
    public int duplicateHulls() {
        return duplicateHulls;
    }

    /** The last refused duplicate, {@code member=… hull=… netIds=…}, for the one WARN about it. */
    public String lastDuplicateHull() {
        return lastDuplicateHull;
    }

    public int failedAttempts() {
        return failedAttempts;
    }

    public int replaysRequested() {
        return replaysRequested;
    }

    public int liveCount() {
        int live = 0;
        for (Entry entry : entries.values()) {
            if (entry.live) {
                live++;
            }
        }
        return live;
    }

    /** Hulls received but neither created nor written off: the ones still being retried. */
    public int pendingCount() {
        int pending = 0;
        for (Entry entry : entries.values()) {
            if (!entry.live && !entry.gone) {
                pending++;
            }
        }
        return pending;
    }

    public int unknownCount() {
        return unknownNetIds.size();
    }

    public int statesForUnknownShips() {
        return statesForUnknownShips;
    }

    public void clear() {
        entries.clear();
        unknownNetIds.clear();
        netIdByMemberId.clear();
        refusedDuplicateNetIds.clear();
        received = 0;
        duplicates = 0;
        duplicateHulls = 0;
        dupesPreSeat = 0;
        dupesResync = 0;
        dupesRedeliver = 0;
        preSeat = false;
        lastDuplicateHull = "";
        created = 0;
        failedAttempts = 0;
        replaysRequested = 0;
        nextReplayAtMillis = 0L;
        replayRequestedOnce = false;
        receivedByOwner.clear();
        createdByOwner.clear();
        goneByOwner.clear();
        statesByOwner.clear();
        statesForUnknownShips = 0;
    }

    /**
     * One line per health tick: what came in, what is in the arena, and the split by owner - the
     * number that says whether it is the client's own hulls or the enemy's that are missing.
     */
    public String healthLine() {
        return "spawns rx=" + received + " created=" + created + " pending=" + pendingCount()
                + " duplicates=" + duplicates + " duplicateHulls=" + duplicateHulls
                + " failed=" + failedAttempts
                + " gone=" + total(goneByOwner) + " replays=" + replaysRequested
                + " unique=" + received
                + " dupesPreSeat=" + dupesPreSeat
                + " dupesResync=" + dupesResync
                + " dupesRedeliver=" + dupesRedeliver
                + " refusedDuplicates=" + refusedDuplicateNetIds.size()
                + " byOwner=" + ownerLine(receivedByOwner, createdByOwner, goneByOwner)
                + "; states byOwner=" + ownerLine(statesByOwner)
                + " unknownShips=" + unknownNetIds.size()
                + " statesForUnknown=" + statesForUnknownShips;
    }

    /** The failed hulls, worst first, for the one WARN that has to explain a missing ship. */
    public String failureSummary() {
        StringBuilder sb = new StringBuilder();
        int listed = 0;
        for (Entry entry : entries.values()) {
            if (entry.live || entry.gone || entry.lastReason.isEmpty()) {
                continue;
            }
            if (listed == MAX_LISTED_IDS) {
                sb.append(", ...");
                break;
            }
            if (listed > 0) {
                sb.append(", ");
            }
            sb.append("netId=").append(entry.spawn.netId())
                    .append(" owner=").append(entry.spawn.owner())
                    .append(" hull=").append(entry.spawn.hullId())
                    .append(" tries=").append(entry.attempts)
                    .append(" reason=").append(entry.lastReason);
            listed++;
        }
        return sb.toString();
    }

    /** The unknown netIds as a wire-safe list, for the replay request's text field. */
    public String unknownSummary() {
        StringBuilder sb = new StringBuilder();
        int listed = 0;
        for (Integer netId : unknownNetIds) {
            if (listed == MAX_LISTED_IDS) {
                sb.append(",+").append(unknownNetIds.size() - MAX_LISTED_IDS);
                break;
            }
            if (listed > 0) {
                sb.append(',');
            }
            sb.append(netId);
            listed++;
        }
        return sb.toString();
    }

    /** A human name for a streamed owner, for the lines a player reads. */
    static String ownerName(int owner) {
        return owner == 0 ? "own" : (owner == 1 ? "enemy" : "owner" + owner);
    }

    private static int total(Map<Integer, Integer> counts) {
        int sum = 0;
        for (Integer value : counts.values()) {
            sum += value == null ? 0 : value;
        }
        return sum;
    }

    private static void count(Map<Integer, Integer> counts, int key, int delta) {
        counts.merge(key, delta, Integer::sum);
    }

    /** {@code {0=own:12/12/0,1=enemy:9/9/0}} - one owner, one slot per map, in order. */
    @SafeVarargs
    private static String ownerLine(Map<Integer, Integer>... maps) {
        Set<Integer> owners = new LinkedHashSet<>();
        for (Map<Integer, Integer> map : maps) {
            owners.addAll(map.keySet());
        }
        StringBuilder sb = new StringBuilder("{");
        boolean firstOwner = true;
        for (Integer owner : owners) {
            if (!firstOwner) {
                sb.append(',');
            }
            firstOwner = false;
            sb.append(owner).append('=').append(ownerName(owner)).append(':');
            for (int i = 0; i < maps.length; i++) {
                if (i > 0) {
                    sb.append('/');
                }
                Integer value = maps[i].get(owner);
                sb.append(value == null ? 0 : value);
            }
        }
        return sb.append('}').toString();
    }
}
