package coop.pvp;

/**
 * R5: when a PvP arena is over, decided without an engine.
 *
 * <p>One instance per arena, fed one observation per authority combat frame:
 * {@code observe(hostAlive, guestAlive, nowMillis)}. It answers {@link Outcome#ONGOING} until one of
 * four honest endings happens, then latches that ending forever (a battle cannot un-end when a late
 * spawn frame arrives):
 *
 * <ul>
 *   <li><b>A side lost its last hull</b> - the other side wins ({@link Reason#LAST_SHIP}).</li>
 *   <li><b>Both sides lost their last hull on the same frame</b> - a draw
 *       ({@link Reason#MUTUAL_ANNIHILATION}).</li>
 *   <li><b>The time limit ran out with both sides still flying</b> - a draw
 *       ({@link Reason#TIME_LIMIT}).</li>
 *   <li><b>One side never put a hull in the arena</b> - the arena was broken, not won: a draw after
 *       {@link #DEFAULT_MISSING_SIDE_GRACE_MILLIS} ({@link Reason#MISSING_SIDE}), or
 *       {@link Reason#NO_SHIPS} when neither side ever appeared.</li>
 * </ul>
 *
 * <p>Two guards keep the count from lying about a live battle:
 * <ul>
 *   <li>{@link #DEFAULT_MIN_DECLARE_MILLIS}: the first frames of a battle have no ships yet on one or
 *       both sides (vanilla deploys a moment after the engine exists), so no ending is declared
 *       before the arena has had time to exist.</li>
 *   <li>The "has ever had a hull" latch: a side that once had ships and now has none has <em>lost</em>
 *       them, which is different from a side that has not spawned yet.</li>
 * </ul>
 *
 * <p>No engine, no clock of its own: every method takes the wall clock. The whole truth table is
 * pinned in {@code CoopPvpMatchTest}.
 */
public final class CoopPvpMatch {

    /** No ending is declared before the arena has been observed this long. */
    public static final long DEFAULT_MIN_DECLARE_MILLIS = 1_500L;
    /** A side that never appeared this long into the arena is a broken setup, not a fighter. */
    public static final long DEFAULT_MISSING_SIDE_GRACE_MILLIS = 30_000L;

    /** What the arena is, as of the last observation. */
    public enum Outcome {
        ONGOING,
        HOST_WIN,
        GUEST_WIN,
        DRAW
    }

    /** Why it ended; {@link #NONE} while it has not. */
    public enum Reason {
        NONE,
        LAST_SHIP,
        MUTUAL_ANNIHILATION,
        TIME_LIMIT,
        MISSING_SIDE,
        NO_SHIPS
    }

    private final long timeLimitMillis;
    private final long minDeclareMillis;
    private final long missingSideGraceMillis;

    private boolean started;
    private long startedAtMillis;
    private boolean hostEverHadHull;
    private boolean guestEverHadHull;
    private Outcome outcome = Outcome.ONGOING;
    private Reason reason = Reason.NONE;
    private long endedAtMillis;

    public CoopPvpMatch(long timeLimitMillis) {
        this(timeLimitMillis, DEFAULT_MIN_DECLARE_MILLIS, DEFAULT_MISSING_SIDE_GRACE_MILLIS);
    }

    /** Every limit handed in, for the tests and for a deliberately longer arena. */
    public CoopPvpMatch(long timeLimitMillis, long minDeclareMillis, long missingSideGraceMillis) {
        this.timeLimitMillis = timeLimitMillis <= 0L
                ? CoopPvpSetup.DEFAULT_TIME_LIMIT_SECONDS * 1000L : timeLimitMillis;
        this.minDeclareMillis = Math.max(0L, minDeclareMillis);
        this.missingSideGraceMillis = Math.max(0L, missingSideGraceMillis);
    }

    /** From a setup, so the arena's own time limit is the one enforced. */
    public static CoopPvpMatch forSetup(CoopPvpSetup setup) {
        return new CoopPvpMatch(setup == null
                ? CoopPvpSetup.DEFAULT_TIME_LIMIT_SECONDS * 1000L
                : setup.timeLimitSeconds() * 1000L);
    }

    /**
     * Records one frame's hull counts and returns the arena's state.
     *
     * @param hostAlive  live, non-hulk, non-fighter hulls the host's team has in the engine
     * @param guestAlive the same for the guest's team
     * @param nowMillis  wall clock (the authority's own supplier)
     */
    public Outcome observe(int hostAlive, int guestAlive, long nowMillis) {
        if (outcome != Outcome.ONGOING) {
            return outcome;
        }
        if (!started) {
            started = true;
            startedAtMillis = nowMillis;
        }
        int host = Math.max(0, hostAlive);
        int guest = Math.max(0, guestAlive);
        if (host > 0) {
            hostEverHadHull = true;
        }
        if (guest > 0) {
            guestEverHadHull = true;
        }
        long elapsed = nowMillis - startedAtMillis;
        if (elapsed < minDeclareMillis) {
            return Outcome.ONGOING;
        }
        if (hostEverHadHull && guestEverHadHull) {
            if (host == 0 && guest == 0) {
                return finish(Outcome.DRAW, Reason.MUTUAL_ANNIHILATION, nowMillis);
            }
            if (host == 0) {
                return finish(Outcome.GUEST_WIN, Reason.LAST_SHIP, nowMillis);
            }
            if (guest == 0) {
                return finish(Outcome.HOST_WIN, Reason.LAST_SHIP, nowMillis);
            }
            if (elapsed >= timeLimitMillis) {
                return finish(Outcome.DRAW, Reason.TIME_LIMIT, nowMillis);
            }
            return Outcome.ONGOING;
        }
        // At least one side has never had a hull. The arena cannot be won by the side that did show
        // up - that would hand out a victory for a broken spawn - so it is a draw once the grace has
        // passed. Both empty is NO_SHIPS (nothing ever spawned); one empty is MISSING_SIDE.
        if (elapsed >= missingSideGraceMillis) {
            return finish(Outcome.DRAW,
                    hostEverHadHull || guestEverHadHull ? Reason.MISSING_SIDE : Reason.NO_SHIPS,
                    nowMillis);
        }
        return Outcome.ONGOING;
    }

    private Outcome finish(Outcome finished, Reason why, long nowMillis) {
        outcome = finished;
        reason = why;
        endedAtMillis = nowMillis;
        return finished;
    }

    public Outcome outcome() {
        return outcome;
    }

    public Reason reason() {
        return reason;
    }

    public boolean finished() {
        return outcome != Outcome.ONGOING;
    }

    /** When the ending was declared, or 0 while the arena is running. */
    public long endedAtMillis() {
        return endedAtMillis;
    }

    /** Seconds the arena actually ran, for the result line. */
    public long elapsedSeconds(long nowMillis) {
        if (!started) {
            return 0L;
        }
        long end = endedAtMillis > 0L ? endedAtMillis : nowMillis;
        return Math.max(0L, (end - startedAtMillis) / 1000L);
    }

    /** True for a win by either side (not a draw). */
    public boolean hasWinner() {
        return outcome == Outcome.HOST_WIN || outcome == Outcome.GUEST_WIN;
    }
}
