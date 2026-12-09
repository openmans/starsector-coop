package coop.interest;

/**
 * The numeric thresholds and pure predicates of the co-op interest model.
 *
 * <p>Two decisions from R13 live here as constants. A system cell is shared by everybody in it at any
 * distance, so no threshold applies there. A hyperspace pair links below {@link #ENTER_SU} and only
 * unlinks above {@link #LEAVE_SU}, which leaves a band between the two - the hysteresis band - where a
 * pair keeps whatever state it already has; that is what stops a pair sitting on the boundary from
 * flickering in and out of a cluster as the two fleets drift a few units. On top of the band, a pair
 * must have been linked for {@link #MIN_DWELL_MS} before it may split, so a momentary jump (a burn
 * through the band, a snapshot arriving out of order) cannot tear a cluster apart.
 *
 * <p>Note the deliberate asymmetry of the two radius predicates: entering is strict (a pair at
 * exactly {@link #ENTER_SU} does <em>not</em> enter, so the documented "under 3000" is literal), while
 * leaving is inclusive ({@code withinLeave(LEAVE_SU)} is true, i.e. the split needs to be strictly
 * beyond 3600). {@link #ENTER_SU} matches the streaming floor already used by
 * {@code coop.fleet.CoopNpcFleetReplicator.RANGE_FLOOR_SU} in the sense of "the same 3000 su", but
 * this package deliberately does not reference it.
 *
 * <p>Engine-free by contract: no game API, no statics with session state, so the model can be
 * exercised headless.
 */
public final class CoopInterestRules {

    /** Below this hyperspace distance a pair is considered together. Entering is strict ({@code <}). */
    public static final float ENTER_SU = 3000f;

    /** Beyond this hyperspace distance a pair may split. Leaving is strict ({@code >}). */
    public static final float LEAVE_SU = 3600f;

    /** How long a pair must have been linked before a split is allowed. */
    public static final long MIN_DWELL_MS = 3000L;

    private CoopInterestRules() {
    }

    /**
     * True when a hyperspace distance is close enough to form a link: strictly under
     * {@link #ENTER_SU}. NaN and negative input fall out as false/true respectively by plain numeric
     * comparison; neither occurs in practice and neither is special-cased.
     */
    public static boolean withinEnter(float distance) {
        return distance < ENTER_SU;
    }

    /**
     * True while a hyperspace distance is still inside the split radius, i.e. at or under
     * {@link #LEAVE_SU}. A pair only splits when this is false.
     */
    public static boolean withinLeave(float distance) {
        return distance <= LEAVE_SU;
    }

    /**
     * True when both cells are the same cell. Two players in one system cell are together regardless
     * of distance; a system cell and the hyperspace cell are never the same cell even if their ids
     * happened to read alike. Null is never a cell.
     */
    public static boolean sameCell(CoopCell a, CoopCell b) {
        return a != null && a.equals(b);
    }
}
