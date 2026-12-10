package coop.colony;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

import static coop.util.CoopText.requireText;

/**
 * P8: the lease on one construction-queue op — who queued it, when, and against which base — and the
 * two ways that lease ends: the clock, and the host's queue.
 *
 * <p><b>Why a queue op needs a lease at all.</b> {@code COLONY_MGMT} replicates the queue as absolute
 * state (see {@link CoopColonyManagement}), so a duplicate delivery is harmless on its own. What is
 * not harmless is an op whose author is gone: the entry keeps sitting in the queue on both engines,
 * it keeps being read as a pending change, and a replayed report can append it to a queue that has
 * already built it — vanilla's {@code ConstructionQueue.addToEnd} appends unconditionally, so the same
 * industry ends up queued twice and builds twice. This table is where such an op is bounded: one
 * record per op with an owner and a deadline, plus the predicate that says whether it may still be
 * applied at all.
 *
 * <p><b>Two exits, not one.</b>
 * <ul>
 *   <li>{@link #accepts} is the fast one. A lease is authored against the base the op was queued on;
 *       once the market's stable fingerprint has moved off that base, the op has either landed (it is
 *       in the queue) or been overwritten (the peer answered with a state without it), and in both
 *       cases applying it again is a second application of one change.</li>
 *   <li>{@link #expire} is the slow one, for what the fast exit cannot cover: the author's client
 *       dropped before its edit ever reached the peer, so nothing moves and nothing settles. The
 *       record is dropped when its TTL runs out instead of living for the rest of the session.</li>
 * </ul>
 *
 * <p><b>Reconnect is not a resume.</b> {@link #rebuildAfterReconnect} reconciles the table against the
 * host's queue, which is canonical: an op the host does not have was never applied there — a refused
 * edit, a report lost with the channel — and nothing may re-send it. An op both sides hold is kept
 * with its provenance. Host ops this client never recorded are adopted without a lease, because the
 * host's queue is already canonical and there is nothing local left to defend them.
 *
 * <p><b>Idempotent by construction.</b> The queue holds at most one entry per industry (vanilla's
 * build button will not queue the same one twice, and {@link CoopColonyManagement#applyQueue} refuses
 * a duplicate), so an op is keyed by {@code marketId + industryId}. A second
 * {@link #enqueue} for the same key returns the sitting record untouched — same owner, same deadline —
 * which is what stops a redelivered report, the host's echo or a double-click from extending an op's
 * life indefinitely.
 *
 * <p>Pure model: no engine type, no clock of its own, no I/O, no threads. Every judgement is taken
 * against the {@code nowMillis} or the base the caller passes, so the same table replays identically
 * in a test.
 */
public final class CoopColonyQueueLease {

    /**
     * How long an op is remembered while nothing settles it.
     *
     * <p>Deliberately far longer than any replication round-trip — a healthy op lives one tick, see
     * {@link #accepts} — and short enough that an op from a client that dropped is forgotten within a
     * session instead of being carried until {@link #reset}. It is not a build timer: expiring a lease
     * forgets who is waiting on the op, it never removes the entry from the queue.
     */
    public static final long DEFAULT_TTL_MILLIS = 120_000L;

    /** Stands in for an author id the caller could not name; the record still expires normally. */
    public static final String UNKNOWN_OWNER = "unknown";

    /**
     * One queued op as this client remembers it.
     *
     * @param marketId         the colony the op belongs to
     * @param item             the queue entry itself: the industry to build and the cost its author
     *                         paid (see {@link CoopColonyManagement.QueueItem})
     * @param ownerId          the player whose edit queued it; {@link #UNKNOWN_OWNER} when the caller
     *                         has no id to give
     * @param enqueuedAtMillis when this client first saw the op, on the caller's clock
     * @param baseHash         {@code State.stableContentFingerprint()} of the market <em>before</em>
     *                         the op was queued, or empty when there was no baseline to name — an op
     *                         recorded on a reconnect tick, or before the first shared state
     */
    public record Entry(String marketId, CoopColonyManagement.QueueItem item, String ownerId,
                        long enqueuedAtMillis, String baseHash) {

        public Entry {
            marketId = requireText(marketId, "marketId");
            Objects.requireNonNull(item, "item");
            ownerId = ownerId == null || ownerId.isBlank() ? UNKNOWN_OWNER : ownerId.trim();
            baseHash = baseHash == null ? "" : baseHash.trim();
        }

        /** The industry this op would build; one queue entry per industry per market. */
        public String industryId() {
            return item.industryId();
        }

        /** The same record under the host's copy of the entry; used when its cost was restated. */
        public Entry withItem(CoopColonyManagement.QueueItem replacement) {
            return new Entry(marketId, replacement, ownerId, enqueuedAtMillis, baseHash);
        }

        /**
         * Whether the lease is still in force at {@code nowMillis}.
         *
         * <p>Half-open, like {@link coop.cell.CellLease}: live strictly before {@code ttlMillis} has
         * elapsed, so "expires at exactly now" is expired rather than "somewhere in the next
         * millisecond". A clock that reads <em>earlier</em> than the record was taken counts as live —
         * a wall-clock correction must not revoke an op that is simply still pending.
         */
        public boolean isLiveAt(long nowMillis, long ttlMillis) {
            long elapsed = nowMillis - enqueuedAtMillis;
            return elapsed < 0L || elapsed < ttlMillis;
        }
    }

    /**
     * What {@link #rebuildAfterReconnect} found, and what the guest must do with each part of it.
     *
     * @param queue the host's queue, canonical and de-duplicated: what this engine must end up holding
     * @param keep  local ops the host also has, with their lease and provenance preserved
     * @param drop  local ops the host does not have, so nothing may re-send them; also removed from
     *              the table
     * @param adopt host ops this client never recorded; no lease, because the host already owns them
     */
    public record Rebuild(List<CoopColonyManagement.QueueItem> queue, List<Entry> keep,
                          List<Entry> drop, List<CoopColonyManagement.QueueItem> adopt) {

        public Rebuild {
            queue = queue == null ? List.of() : List.copyOf(queue);
            keep = keep == null ? List.of() : List.copyOf(keep);
            drop = drop == null ? List.of() : List.copyOf(drop);
            adopt = adopt == null ? List.of() : List.copyOf(adopt);
        }

        /** True when the host's queue holds nothing this client did not already hold. */
        public boolean isUnchanged() {
            return drop.isEmpty() && adopt.isEmpty();
        }
    }

    /** Keyed by {@code marketId \u0000 industryId}, so the map iterates in a stable, testable order. */
    private final Map<String, Entry> entries = new TreeMap<>();

    /**
     * Record that {@code item} was queued on {@code marketId} by {@code ownerId}.
     *
     * <p>Idempotent per {@code marketId + industryId}: when a record already exists it is returned
     * unchanged, owner and deadline included. That is the point — a redelivered report, the host's
     * echo or a second click asks the same question and must not push the expiry out.
     *
     * @param baseHash the market's stable fingerprint before the op was queued, or empty
     * @return the record now in force for this op (the sitting one if there was one)
     */
    public Entry enqueue(String marketId, CoopColonyManagement.QueueItem item, String ownerId,
                         long nowMillis, String baseHash) {
        String market = requireText(marketId, "marketId");
        Objects.requireNonNull(item, "item");
        Entry existing = entries.get(key(market, item.industryId()));
        if (existing != null) {
            return existing;
        }
        Entry entry = new Entry(market, item, ownerId, nowMillis, baseHash);
        entries.put(key(market, item.industryId()), entry);
        return entry;
    }

    /**
     * Whether {@code entry} may still be applied to an engine whose stable fingerprint is
     * {@code currentBaseHash}.
     *
     * <p>True while the base the op was queued on is still the base the market holds: nothing in the
     * queue can be reflecting it yet. False once the base has moved — see the class comment for why
     * that is the moment the op stops being pending.
     *
     * <p>An entry with <b>no</b> base is accepted: there is nothing to compare it against, and
     * refusing it would silently drop a change nobody re-sends. Its TTL is what bounds it. A caller
     * that cannot name its own base, on the other hand, is refused: it cannot tell a fresh op from a
     * replay, and that is exactly the case this predicate exists to reject.
     */
    public boolean accepts(Entry entry, String currentBaseHash) {
        if (entry == null) {
            return false;
        }
        String base = entry.baseHash();
        if (base.isEmpty()) {
            return true;
        }
        return currentBaseHash != null && base.equals(currentBaseHash.trim());
    }

    /**
     * Drop every record whose lease has run out at {@code nowMillis}.
     *
     * @param nowMillis the caller's clock
     * @param ttlMillis how long a record is honoured; must be positive
     * @return the records removed, in table order — the op from a client that dropped, and nothing
     *         else, when nothing has touched the market since
     */
    public List<Entry> expire(long nowMillis, long ttlMillis) {
        if (ttlMillis <= 0L) {
            throw new IllegalArgumentException("ttlMillis must be positive: " + ttlMillis);
        }
        return removeWhere(entry -> !entry.isLiveAt(nowMillis, ttlMillis));
    }

    /**
     * Drop the records for {@code marketId} whose industry is no longer in {@code queue} — the op was
     * built, cancelled or removed, so there is nothing left to defend.
     *
     * @param queue the market's current queue; null or empty means every record for it goes
     * @return the records removed
     */
    public List<Entry> forgetMissing(String marketId, List<CoopColonyManagement.QueueItem> queue) {
        String market = requireText(marketId, "marketId");
        Set<String> present = new LinkedHashSet<>();
        if (queue != null) {
            for (CoopColonyManagement.QueueItem item : queue) {
                if (item != null) {
                    present.add(item.industryId());
                }
            }
        }
        return removeWhere(entry -> entry.marketId().equals(market)
                && !present.contains(entry.industryId()));
    }

    /**
     * Reconcile this table against the host's queue, which is canonical after a reconnect.
     *
     * <p>Guest-side: what the host does not have was never applied there, so its record goes and
     * nothing may re-send it; what both have keeps its owner and deadline; what only the host has is
     * adopted without a record. The host's queue is de-duplicated on the way in — one entry per
     * industry, first occurrence wins — because a doubled entry is one op, not two builds.
     *
     * @param marketId  the colony being rebuilt
     * @param hostQueue the host's queue for it; null reads as an empty queue, which drops everything
     *                  this client had pending there
     * @return the breakdown; the table is left holding exactly {@link Rebuild#keep}
     */
    public Rebuild rebuildAfterReconnect(String marketId,
                                         List<CoopColonyManagement.QueueItem> hostQueue) {
        String market = requireText(marketId, "marketId");
        List<CoopColonyManagement.QueueItem> canonical = canonical(hostQueue);
        List<Entry> drop = forgetMissing(market, canonical);
        List<Entry> keep = new ArrayList<>();
        List<CoopColonyManagement.QueueItem> adopt = new ArrayList<>();
        for (CoopColonyManagement.QueueItem item : canonical) {
            Entry tracked = entries.get(key(market, item.industryId()));
            if (tracked == null) {
                adopt.add(item);
                continue;
            }
            // The host's copy is the canonical one: same op, possibly a restated cost.
            Entry kept = tracked.withItem(item);
            entries.put(key(market, item.industryId()), kept);
            keep.add(kept);
        }
        return new Rebuild(canonical, keep, drop, adopt);
    }

    /** The record for one op, or null when nothing is leased for it. */
    public Entry find(String marketId, String industryId) {
        return entries.get(key(requireText(marketId, "marketId"),
                requireText(industryId, "industryId")));
    }

    /** Every record for one market, in table order. A copy: mutating it does not touch the table. */
    public List<Entry> pendingFor(String marketId) {
        String market = requireText(marketId, "marketId");
        List<Entry> found = new ArrayList<>();
        for (Entry entry : entries.values()) {
            if (entry.marketId().equals(market)) {
                found.add(entry);
            }
        }
        return List.copyOf(found);
    }

    /** Every record, in table order. */
    public List<Entry> entries() {
        return List.copyOf(entries.values());
    }

    /**
     * Give up one op's record.
     *
     * @return true when a record was there to remove
     */
    public boolean release(String marketId, String industryId) {
        return entries.remove(key(requireText(marketId, "marketId"),
                requireText(industryId, "industryId"))) != null;
    }

    public int size() {
        return entries.size();
    }

    /** Forget every record; session teardown. */
    public void reset() {
        entries.clear();
    }

    private List<Entry> removeWhere(Predicate<Entry> dead) {
        List<Entry> removed = new ArrayList<>();
        Iterator<Entry> it = entries.values().iterator();
        while (it.hasNext()) {
            Entry entry = it.next();
            if (dead.test(entry)) {
                removed.add(entry);
                it.remove();
            }
        }
        return List.copyOf(removed);
    }

    /**
     * One entry per industry, first occurrence wins. Vanilla's queue is an ordered set of industries —
     * {@code ConstructionQueueItem.id} is the industry, and the build button refuses a second copy — so
     * a host queue naming one twice is a doubled record, not two ops.
     */
    private static List<CoopColonyManagement.QueueItem> canonical(
            List<CoopColonyManagement.QueueItem> queue) {
        if (queue == null || queue.isEmpty()) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        List<CoopColonyManagement.QueueItem> out = new ArrayList<>(queue.size());
        for (CoopColonyManagement.QueueItem item : queue) {
            if (item != null && seen.add(item.industryId())) {
                out.add(item);
            }
        }
        return List.copyOf(out);
    }

    /** NUL is not legal in an industry id, so it cannot make two keys collide. */
    private static String key(String marketId, String industryId) {
        return marketId + '\u0000' + industryId;
    }
}
