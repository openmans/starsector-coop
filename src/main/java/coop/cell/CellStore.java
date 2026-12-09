package coop.cell;

import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * In-memory, versioned state of every cell: the "state" row of the V4 source of truth.
 *
 * <p>A cell is written only by the holder of a live {@link CellLease} (checked against the registry at
 * the write's {@code nowMillis}), and only as a succession of versions. The acceptance rules, in the
 * order they are applied:
 * <ol>
 *   <li>No live lease for the cell - {@link CellWriteResult#NO_LEASE}.</li>
 *   <li>The live lease belongs to someone else - {@link CellWriteResult#NOT_OWNER}.</li>
 *   <li>{@code base == null} but the cell already has state, or {@code base != null} but the cell has
 *       none - {@link CellWriteResult#CONFLICT}: a null base is legal for the first write only.</li>
 *   <li>{@code base} differs from the current version - {@link CellWriteResult#CONFLICT}. This is the
 *       fork case: two writers grew different histories from one version, and the second one is
 *       rejected rather than merged.</li>
 *   <li>{@code seq <= base.seq()} - {@link CellWriteResult#STALE_SEQ}; a write must move the cell
 *       forward, and equal sequence numbers are not forward.</li>
 *   <li>Otherwise the write is applied as {@link CellVersion}{@code (writerId, seq, base)} with the
 *       supplied state hash - {@link CellWriteResult#ACCEPTED}.</li>
 * </ol>
 *
 * <p>Every refusal leaves the cell exactly as it was: version and hash are replaced only by an
 * accepted write, so a rejected conflict can never bleed a newer state in through the side door.
 *
 * <p>{@link #reset()} clears the cell state only. Leases are the registry's, and stay put unless the
 * caller also calls {@link CellLeaseRegistry#reset()}; the two are separate on purpose, because a
 * cell's state and the right to simulate it are restored by different parts of a reconnect.
 *
 * <p>Not thread-safe, engine-free: a pure model driven from the tick that owns the cell stream.
 */
public final class CellStore {

    private record CellState(CellVersion version, String stateHash) {
        CellState {
            Objects.requireNonNull(version, "version");
            Objects.requireNonNull(stateHash, "stateHash");
        }
    }

    private final CellLeaseRegistry leases;
    private final Map<String, CellState> cells = new TreeMap<>();

    /** A store with its own default lease registry. */
    public CellStore() {
        this(new CellLeaseRegistry());
    }

    /**
     * A store on top of an existing lease registry.
     *
     * @param leases the lease table writes are authorised against; not copied
     */
    public CellStore(CellLeaseRegistry leases) {
        this.leases = Objects.requireNonNull(leases, "leases");
    }

    /** The lease registry this store authorises writes against. */
    public CellLeaseRegistry leases() {
        return leases;
    }

    /**
     * Offer a write and, if every rule holds, apply it.
     *
     * @param cellKey    which cell
     * @param writerId   who wrote it; must be the lease holder
     * @param seq        the writer's sequence number for this cell; must be non-negative
     * @param base       the version the write was made from, or null for a cell's first write
     * @param stateHash  the hash of the state being written; must not be blank
     * @param nowMillis  the caller's clock, used only to judge the lease
     * @return the outcome; the cell is only modified on {@link CellWriteResult#ACCEPTED}
     */
    public CellWriteResult accept(String cellKey, String writerId, long seq, CellVersion base,
                                  String stateHash, long nowMillis) {
        requireNonBlank(cellKey, "cellKey");
        requireNonBlank(writerId, "writerId");
        requireNonBlank(stateHash, "stateHash");
        if (seq < 0L) {
            throw new IllegalArgumentException("seq must not be negative: " + seq);
        }

        CellLease lease = leases.ownerOf(cellKey, nowMillis);
        if (lease == null) {
            return CellWriteResult.NO_LEASE;
        }
        if (!lease.ownerId().equals(writerId)) {
            return CellWriteResult.NOT_OWNER;
        }

        CellState current = cells.get(cellKey);
        if (base == null) {
            if (current != null) {
                return CellWriteResult.CONFLICT;
            }
        } else {
            if (current == null || !current.version().equals(base)) {
                return CellWriteResult.CONFLICT;
            }
            if (seq <= base.seq()) {
                return CellWriteResult.STALE_SEQ;
            }
        }

        cells.put(cellKey, new CellState(new CellVersion(writerId, seq, base), stateHash));
        return CellWriteResult.ACCEPTED;
    }

    /**
     * The current version of a cell, or null when it has never been written.
     *
     * @param cellKey which cell
     */
    public CellVersion currentVersion(String cellKey) {
        requireNonBlank(cellKey, "cellKey");
        CellState state = cells.get(cellKey);
        return state == null ? null : state.version();
    }

    /**
     * The hash of a cell's current state, or null when it has never been written.
     *
     * @param cellKey which cell
     */
    public String currentHash(String cellKey) {
        requireNonBlank(cellKey, "cellKey");
        CellState state = cells.get(cellKey);
        return state == null ? null : state.stateHash();
    }

    /**
     * Whether a cell has ever been written (and not been reset since).
     *
     * @param cellKey which cell
     */
    public boolean has(String cellKey) {
        requireNonBlank(cellKey, "cellKey");
        return cells.containsKey(cellKey);
    }

    /** Forget every cell's state; leases are untouched (see the class comment). */
    public void reset() {
        cells.clear();
    }

    private static void requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
