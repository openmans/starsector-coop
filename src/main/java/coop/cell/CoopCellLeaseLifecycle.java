package coop.cell;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * P3: one place that decides who may write a cell, and when that right lapses.
 *
 * <p>The pieces existed since the R13 model pass ({@link CellLeaseRegistry}, {@link CellStore}) but
 * nothing in the engine used them: ownership was whatever the code path happened to do. This facade is
 * the thing the pump talks to, so "who owns this cell" has exactly one answer and one log line per
 * transition.
 *
 * <p>The rules it enforces, in order:
 * <ol>
 *   <li>A cell is owned by exactly one player at a time.</li>
 *   <li>Ownership is a lease with a TTL, renewed by its owner; a silent owner loses it.</li>
 *   <li>Entering a cell nobody owns takes it; entering one somebody owns does not evict them - the
 *   newcomer adopts their state instead (that is the merge the roadmap forbids doing the other way
 *   round).</li>
 *   <li>Leaving releases, so a partner standing there can take over on his next tick.</li>
 * </ol>
 */
public final class CoopCellLeaseLifecycle {

    /** Outcome of an {@link #enter} call. */
    public enum Enter {
        /** Nobody held it; this player is the owner now. */
        ADOPTED,
        /** This player already held it; the lease was renewed. */
        RENEWED,
        /** Somebody else holds it; nothing changed and this player must adopt their state. */
        HELD_BY_OTHER
    }

    private final CellLeaseRegistry leases;
    private final List<String> events = new ArrayList<>();

    public CoopCellLeaseLifecycle() {
        this(new CellLeaseRegistry());
    }

    public CoopCellLeaseLifecycle(CellLeaseRegistry leases) {
        this.leases = Objects.requireNonNull(leases, "leases");
    }

    public CellLeaseRegistry leases() {
        return leases;
    }

    /**
     * Take or keep a cell.
     *
     * @param cellKey  the cell (a system id, or the hyperspace cell key)
     * @param playerId who is asking; blank means "nobody", which never takes a lease
     * @param rank     the writer rank to grant on a free cell
     * @param nowMillis caller clock
     */
    public Enter enter(String cellKey, String playerId, CoopWriterRank rank, long nowMillis) {
        String cell = trim(cellKey);
        String who = trim(playerId);
        if (cell.isEmpty() || who.isEmpty()) {
            return Enter.HELD_BY_OTHER;
        }
        CellLease owner = leases.ownerOf(cell, nowMillis);
        if (owner == null) {
            leases.grant(cell, who, rank == null ? CoopWriterRank.GUEST : rank, nowMillis);
            note("adopted " + cell + " by " + who);
            return Enter.ADOPTED;
        }
        if (owner.ownerId().equals(who)) {
            leases.renew(cell, who, nowMillis);
            return Enter.RENEWED;
        }
        return Enter.HELD_BY_OTHER;
    }

    /**
     * Give a cell back; no-op when this player does not hold it.
     *
     * <p>Takes the caller's clock rather than reading one: the lease registry judges expiry against
     * whatever {@code nowMillis} its holder passes, and a second, private clock inside this method
     * would make a live lease look expired (or a dead one look live) depending on the machine's uptime.
     */
    public boolean leave(String cellKey, String playerId, long nowMillis) {
        String cell = trim(cellKey);
        String who = trim(playerId);
        if (cell.isEmpty() || who.isEmpty()) {
            return false;
        }
        CellLease owner = leases.ownerOf(cell, nowMillis);
        boolean held = owner != null && owner.ownerId().equals(who);
        leases.release(cell, who);
        if (held) {
            note("released " + cell + " by " + who);
        }
        return held;
    }

    /** Drops every lease whose owner went silent; returns the cells that lapsed. */
    public List<String> sweep(long nowMillis) {
        List<String> expired = leases.sweepExpired(nowMillis);
        for (String cell : expired) {
            note("expired " + cell);
        }
        return expired;
    }

    /** The current owner of a cell, or "" when nobody holds it. */
    public String ownerOf(String cellKey, long nowMillis) {
        String cell = trim(cellKey);
        if (cell.isEmpty()) {
            return "";
        }
        CellLease owner = leases.ownerOf(cell, nowMillis);
        return owner == null ? "" : owner.ownerId();
    }

    /** Whether {@code playerId} may write this cell right now. */
    public boolean mayWrite(String cellKey, String playerId, long nowMillis) {
        String cell = trim(cellKey);
        if (cell.isEmpty()) {
            return false;
        }
        CellLease owner = leases.ownerOf(cell, nowMillis);
        return owner != null && owner.ownerId().equals(trim(playerId));
    }

    /** Every transition this facade made, oldest first (bounded: the last 64). */
    public List<String> events() {
        return List.copyOf(events);
    }

    public void reset() {
        leases.reset();
        events.clear();
    }

    private void note(String line) {
        events.add(line);
        while (events.size() > 64) {
            events.remove(0);
        }
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
