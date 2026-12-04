package coop.save;

/**
 * Guest side of the "one player loads, everyone loads" notice: a nudge for a player who was told
 * which campaign the host loaded and did not follow.
 *
 * <p><b>Why a timer at all.</b> {@link CoopSaveLoadSync#openLoadFor} opens the vanilla load picker
 * with a line naming the save to pick, and that is the whole of what the mod can do about the load
 * itself (the engine's loader is unreachable from the script sandbox - see that class). A player who
 * closes the picker, or whose picker never opened because the campaign UI was busy, is left in the
 * old campaign with a dead session and one line that has already scrolled away. This holds onto the
 * two facts that line carried - which campaign, which save - and hands them back once the player has
 * had a reasonable time to act, and then at most once per {@link #REPEAT_MILLIS}.
 *
 * <p><b>Not armed without a save.</b> When this install has no save of the campaign there is nothing
 * to load and repeating "load your save" would be a lie; {@link CoopSaveLoadSync} already said the
 * once-only thing that can be said ("ask your partner for the save").
 *
 * <p><b>It stops by itself.</b> Loading any campaign tears the pump that owns this down
 * ({@code CoopModPlugin.onGameLoad}), so "still ticking" is the same condition as "did not load" -
 * no extra bookkeeping is needed to notice the player followed the nudge.
 *
 * <p>Pure state and text, no engine: the pump feeds it a clock and posts whatever {@link #dueText}
 * returns. That is what makes the timing testable without a game.
 */
public final class CoopSessionLoadReminder {

    /**
     * How long the guest gets to act on the load screen before the first nudge, in milliseconds.
     * Long enough to read a picker and pick a save, short enough that a player who closed it by
     * accident is reminded while they still remember why the session ended.
     */
    public static final long DELAY_MILLIS = 20_000L;

    /** Minimum gap between two nudges for the same SESSION_LOAD; the feed's own floor is the same. */
    public static final long REPEAT_MILLIS = 30_000L;

    /**
     * How many times one SESSION_LOAD is nudged. Three is about a minute: enough for a player who
     * alt-tabbed or read the picker slowly, short of the point where an identical line every thirty
     * seconds for the rest of a solo session becomes noise the player learns to ignore. The line
     * stays in the feed and the intel event log after that.
     */
    public static final int MAX_NUDGES = 3;

    private boolean armed;
    private String campaignId = "";
    private String saveLabel = "";
    private long nextNudgeAtMillis;
    private int nudgesSent;
    /** True once the nudge budget ran out with the guest still not loading. */
    private boolean timedOut;

    /** Arms (or re-arms, replacing the previous campaign) the nudge for one SESSION_LOAD. */
    public void arm(String campaignId, String saveLabel, long now) {
        this.campaignId = campaignId == null ? "" : campaignId.trim();
        this.saveLabel = saveLabel == null ? "" : saveLabel.trim();
        this.armed = !this.campaignId.isEmpty();
        this.nextNudgeAtMillis = now + DELAY_MILLIS;
        this.nudgesSent = 0;
        this.timedOut = false;
    }

    /** Forgets the nudge, e.g. when the session it belongs to ends. Safe to call when not armed. */
    public void clear() {
        armed = false;
        campaignId = "";
        saveLabel = "";
        nextNudgeAtMillis = 0L;
        nudgesSent = 0;
        timedOut = false;
    }

    public boolean armed() {
        return armed;
    }

    /**
     * True when the guest was nudged {@link #MAX_NUDGES} times and still did not load. This is the
     * SESSION_LOAD timeout: the session is over, the last line stays in the feed and the intel log,
     * and nothing more will be said. It is not the same as "not armed" - a cleared reminder never
     * timed out.
     */
    public boolean timedOut() {
        return timedOut;
    }

    /** The campaign this nudge is about, or {@code ""} when not armed. */
    public String campaignId() {
        return campaignId;
    }

    /** The save the player is being asked to load, or {@code ""} when not armed. */
    public String saveLabel() {
        return saveLabel;
    }

    /**
     * The line to post at {@code now}, or {@code null} when there is nothing to say yet - not armed,
     * still inside {@link #DELAY_MILLIS}, or less than {@link #REPEAT_MILLIS} since the last nudge.
     * Callers post whatever comes back and do not track their own timers.
     */
    public String dueText(long now) {
        if (!armed || nudgesSent >= MAX_NUDGES || now < nextNudgeAtMillis) {
            return null;
        }
        nudgesSent++;
        if (nudgesSent >= MAX_NUDGES) {
            // The last nudge this SESSION_LOAD gets; the line stays in the feed and the intel log.
            armed = false;
            timedOut = true;
        }
        nextNudgeAtMillis = now + REPEAT_MILLIS;
        return CoopSaveLoadSync.reminderText(campaignId, saveLabel);
    }
}
