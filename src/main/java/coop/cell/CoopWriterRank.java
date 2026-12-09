package coop.cell;

/**
 * Who wins when two players want the same cell.
 *
 * <p>The R13 rule is a one-step tie-break, not a vote: the host outranks a guest, and equal ranks
 * never beat each other. That is deliberate - ownership is stable, so a second guest cannot take a
 * live lease from the first guest (or from the host) just by asking again, and the only rank-based
 * steal in the model is the host reclaiming a cell a guest was holding.
 *
 * <p>{@link #winsOver} answers the strict question "does this rank beat that rank", so it is false
 * for equal ranks and false for {@code null}. Callers can therefore use it directly as the
 * "may take the lease" predicate without a separate equality check.
 */
public enum CoopWriterRank {

    /** The host: owns the world clock and may reclaim any cell it wants. */
    HOST(1),
    /** A guest: may hold any cell no stronger writer is using. */
    GUEST(0);

    private final int precedence;

    CoopWriterRank(int precedence) {
        this.precedence = precedence;
    }

    /**
     * Whether this rank strictly outranks {@code other}.
     *
     * @param other the rank to compare against; {@code null} is never outranked by anything
     * @return true only when this rank is strictly stronger than {@code other}
     */
    public boolean winsOver(CoopWriterRank other) {
        return other != null && precedence > other.precedence;
    }
}
