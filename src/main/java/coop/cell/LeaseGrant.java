package coop.cell;

import java.util.Objects;

/**
 * What {@link CellLeaseRegistry#grant} did with a request.
 *
 * <p>It is a record rather than a boolean because the two interesting halves are both needed by the
 * caller: whether it holds the cell now, and the lease that is in force after the call. On a refusal
 * {@link #lease()} is the incumbent's still-live lease, so the caller can report who holds the cell
 * (and until when) instead of guessing.
 *
 * @param outcome whether the lease was newly granted, extended, taken by rank or refused
 * @param lease   the cell's lease after the call; never null
 */
public record LeaseGrant(Outcome outcome, CellLease lease) {

    /** The four things a grant request can do. */
    public enum Outcome {
        /** The cell was unleased (or its lease had expired) and is now held by the requester. */
        GRANTED,
        /** The requester already held a live lease, and its expiry moved forward. */
        RENEWED,
        /** The requester outranked the live holder and took the cell from it. */
        STOLEN,
        /** A live lease held by someone the requester does not outrank; nothing changed. */
        DENIED
    }

    public LeaseGrant {
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(lease, "lease");
    }

    /** Whether the requester holds the cell after this call. */
    public boolean granted() {
        return outcome != Outcome.DENIED;
    }
}
