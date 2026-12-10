package coop.time;

/**
 * P4a (experimental): how many campaign days the guest is behind the host, and how far it may close
 * that gap in one tick.
 *
 * <p>The snapshot has always carried the host's campaign day; nothing applied it, so mission
 * deadlines, colony income and everything else that reads the calendar could disagree between the two
 * machines. Applying it must not jump months: a single {@code set(...)} that lands three months ahead
 * fires vanilla's monthly tick for every skipped month at once, with the colony and intel consequences
 * of all of them (that is exactly the "risky" part this lives behind the experimental switch for).
 *
 * <p>So the rule is one day per tick, never backwards, and never more than the caller allows.
 */
public final class CoopCalendarCatchUp {

    /** One campaign day in milliseconds, the unit the wire timestamp uses. */
    public static final long DAY_MILLIS = 86_400_000L;

    private CoopCalendarCatchUp() {
    }

    /**
     * Days to advance this tick.
     *
     * @param hostTimestamp the host's clock stamp from the snapshot
     * @param myTimestamp   this client's clock stamp
     * @param maxPerTick    hard cap; must be at least 1
     * @return 0 when nothing should move (equal, ahead, or no measurement), else 1..maxPerTick
     */
    public static int daysToAdvance(long hostTimestamp, long myTimestamp, int maxPerTick) {
        if (maxPerTick < 1 || hostTimestamp <= 0L || myTimestamp <= 0L) {
            return 0;
        }
        long behind = hostTimestamp - myTimestamp;
        if (behind < DAY_MILLIS) {
            // Less than a day behind: nothing to do. A partial day is normal latency, not a drift.
            return 0;
        }
        long days = behind / DAY_MILLIS;
        return (int) Math.min(days, maxPerTick);
    }
}
