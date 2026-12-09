package coop.cell;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Who may simulate and write each cell right now: the host-side lease table of the V4 model.
 *
 * <p>Cells are keyed by the opaque string the caller uses everywhere else (see
 * {@link CoopCellKey} for the projection of the interest model's cell onto that key). The table
 * holds at most one live lease per cell, and every read considers expiry, so an expired lease is
 * never returned and never keeps the cell blocked: it is dropped the moment it is observed or
 * {@linkplain #sweepExpired swept}.
 *
 * <p>Grant rules, all in terms of the caller's {@code nowMillis} (there is no internal clock):
 * <ul>
 *   <li>No live lease (or an expired one) - the requester gets a fresh lease for
 *       {@link #DEFAULT_TTL_MILLIS}.</li>
 *   <li>The requester already holds the live lease - it is <em>renewed</em>: expiry moves to
 *       {@code now + ttl}, the original grant time and rank are kept. Renewal deliberately does not
 *       re-rank the holder; otherwise a guest could upgrade itself just by asking again, and
 *       host-over-guest would stop meaning anything.</li>
 *   <li>Someone else holds the live lease - <em>refused</em> and nothing changes, unless the
 *       requester's rank {@linkplain CoopWriterRank#winsOver strictly outranks} the holder's
 *       (host over guest), in which case the lease is <em>stolen</em> and reissued to the
 *       requester. Equal ranks never steal from each other, so two guests cannot flip a cell back
 *       and forth.</li>
 * </ul>
 *
 * <p>Deterministic: entries are kept in a sorted map, so {@link #sweepExpired} reports its removals in
 * cell-key order regardless of grant order. Not thread-safe; it is a model driven from the tick that
 * owns the cell stream, exactly like {@link CellStore}.
 */
public final class CellLeaseRegistry {

    /** The lease length from the R13 decision: 20 seconds, renewed while the holder is present. */
    public static final long DEFAULT_TTL_MILLIS = 20_000L;

    private final long ttlMillis;
    private final Map<String, CellLease> leases = new TreeMap<>();

    /** A registry with the default 20 s lease. */
    public CellLeaseRegistry() {
        this(DEFAULT_TTL_MILLIS);
    }

    /**
     * A registry with a custom lease length.
     *
     * @param ttlMillis how long a grant lasts; must be positive
     */
    public CellLeaseRegistry(long ttlMillis) {
        if (ttlMillis <= 0L) {
            throw new IllegalArgumentException("ttlMillis must be positive: " + ttlMillis);
        }
        this.ttlMillis = ttlMillis;
    }

    /** The lease length this registry issues, in milliseconds. */
    public long ttlMillis() {
        return ttlMillis;
    }

    /**
     * Ask for a cell, applying the rules in the class comment.
     *
     * @param cellKey    which cell
     * @param ownerId    who is asking
     * @param rank       the requester's rank, used only to decide a steal
     * @param nowMillis  the caller's clock
     * @return what happened, plus the lease in force afterwards (the incumbent's on a refusal)
     */
    public LeaseGrant grant(String cellKey, String ownerId, CoopWriterRank rank, long nowMillis) {
        requireNonBlank(cellKey, "cellKey");
        requireNonBlank(ownerId, "ownerId");
        Objects.requireNonNull(rank, "rank");

        CellLease live = liveOrNull(cellKey, nowMillis);
        if (live == null) {
            return new LeaseGrant(LeaseGrant.Outcome.GRANTED,
                    store(new CellLease(cellKey, ownerId, rank, nowMillis, expiry(nowMillis))));
        }
        if (live.ownerId().equals(ownerId)) {
            CellLease renewed = new CellLease(
                    cellKey, ownerId, live.rank(), live.grantedAtMillis(), expiry(nowMillis));
            return new LeaseGrant(LeaseGrant.Outcome.RENEWED, store(renewed));
        }
        if (rank.winsOver(live.rank())) {
            return new LeaseGrant(LeaseGrant.Outcome.STOLEN,
                    store(new CellLease(cellKey, ownerId, rank, nowMillis, expiry(nowMillis))));
        }
        return new LeaseGrant(LeaseGrant.Outcome.DENIED, live);
    }

    /**
     * Extend a live lease the caller already holds.
     *
     * @param cellKey   which cell
     * @param ownerId   who is renewing
     * @param nowMillis the caller's clock
     * @return true if the caller held the live lease and it was extended; false otherwise, with no
     *         change (an expired lease is dropped, so renewing after expiry always fails)
     */
    public boolean renew(String cellKey, String ownerId, long nowMillis) {
        requireNonBlank(cellKey, "cellKey");
        requireNonBlank(ownerId, "ownerId");

        CellLease live = liveOrNull(cellKey, nowMillis);
        if (live == null || !live.ownerId().equals(ownerId)) {
            return false;
        }
        store(new CellLease(
                cellKey, ownerId, live.rank(), live.grantedAtMillis(), expiry(nowMillis)));
        return true;
    }

    /**
     * Give a cell up. Only the holder's release has any effect; a release by anyone else is ignored,
     * so a stale {@code release} from a former owner cannot drop the current one's lease.
     *
     * @param cellKey which cell
     * @param ownerId who is releasing
     */
    public void release(String cellKey, String ownerId) {
        requireNonBlank(cellKey, "cellKey");
        requireNonBlank(ownerId, "ownerId");

        CellLease live = leases.get(cellKey);
        if (live != null && live.ownerId().equals(ownerId)) {
            leases.remove(cellKey);
        }
    }

    /**
     * The lease in force for a cell, or null when nobody holds it (an expired lease is removed here).
     *
     * @param cellKey   which cell
     * @param nowMillis the caller's clock
     */
    public CellLease ownerOf(String cellKey, long nowMillis) {
        requireNonBlank(cellKey, "cellKey");
        return liveOrNull(cellKey, nowMillis);
    }

    /**
     * Drop every lease that has expired by {@code nowMillis}.
     *
     * @param nowMillis the caller's clock
     * @return the keys whose leases were removed, in ascending key order
     */
    public List<String> sweepExpired(long nowMillis) {
        List<String> removed = new ArrayList<>();
        Iterator<CellLease> it = leases.values().iterator();
        while (it.hasNext()) {
            CellLease lease = it.next();
            if (!lease.isValidAt(nowMillis)) {
                removed.add(lease.cellKey());
                it.remove();
            }
        }
        return List.copyOf(removed);
    }

    /** Forget every lease, live or not. */
    public void reset() {
        leases.clear();
    }

    private CellLease store(CellLease lease) {
        leases.put(lease.cellKey(), lease);
        return lease;
    }

    private CellLease liveOrNull(String cellKey, long nowMillis) {
        CellLease lease = leases.get(cellKey);
        if (lease == null) {
            return null;
        }
        if (lease.isValidAt(nowMillis)) {
            return lease;
        }
        // Expiry is enforced on read as well as on sweep: a caller that never sweeps must still never
        // see a dead holder, and the dead entry must not survive to make a later grant look stolen.
        leases.remove(cellKey);
        return null;
    }

    private long expiry(long nowMillis) {
        return nowMillis + ttlMillis;
    }

    private static void requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
