package coop.ui;

/**
 * Marks "one of the coop's own intel pages is on screen right now".
 *
 * <p>The coop pages (Coop Session with Players/Kick/Help, Coop Options, session stats) are views the
 * mod itself tells players to open mid-play. Vanilla pauses the local game behind the intel tab, and
 * the shared screen pause then froze the partner's world for as long as the page stayed open - which
 * reads as "the pause never lifts", because the player who opened it has no idea they are holding
 * anybody. These pages therefore do not count as a pause.
 *
 * <p>The marker is a timestamp with a short TTL: {@code createLargeDescription} is called every frame
 * while the page is shown, so a page that stops being drawn stops exempting after the TTL.
 */
public final class CoopIntelPages {

    private static final long VISIBLE_TTL_MILLIS = 750L;

    private static volatile long lastVisibleAtMillis;

    private CoopIntelPages() {
    }

    /** Called from a coop intel page's per-frame description build. */
    public static void markVisible(long nowMillis) {
        lastVisibleAtMillis = nowMillis;
    }

    /** True while a coop intel page is being drawn. */
    public static boolean visibleNow(long nowMillis) {
        long last = lastVisibleAtMillis;
        return last > 0L && nowMillis - last <= VISIBLE_TTL_MILLIS;
    }

    /** Test seam. */
    public static void clearForTests() {
        lastVisibleAtMillis = 0L;
    }
}
