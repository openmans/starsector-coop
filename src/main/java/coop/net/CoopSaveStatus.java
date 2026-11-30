package coop.net;

import coop.ui.CoopUiLang;

/**
 * R8.3: "both of us have saved" — the state behind the feed lines and the HUD row that tell a
 * player it is safe to quit.
 *
 * <p><b>Why a new fact had to exist at all.</b> The coordinated save already had a channel, but only
 * half of one: {@code SAVE_CHECKPOINT} says "the host saved, autosave now" and
 * {@code SAVE_CHECKPOINT_RESULT} reports a guest's autosave <em>only when it had to wait behind a
 * screen</em>. The ordinary case — the guest's autosave runs on the frame it was ordered — produces
 * no message at all, so the host had no way to learn that the second save landed. That is the one
 * sentence this feature exists to say: "оба сохранились, можно выходить". So each side now reports
 * its own completed save over {@link coop.net.CoopMessages.Type#SAVE_STATUS}; this class is what both
 * sides keep of that, and it is deliberately engine-free so the pairing rules can be tested.
 *
 * <p><b>A round, not a timestamp.</b> Two players' wall clocks disagree and a save can be minutes
 * late (a guest behind a screen may take up to {@code CoopSaveCheckpoint.SAFETY_CAP_MILLIS}). Pairing
 * on clock distance would therefore either lie or never fire. Instead a <em>round</em> is open from
 * the first save of either side and completes when the other side has saved too. Counters are reset
 * to nought on completion, so the next save — by either side — opens the next round, and the HUD row
 * disappears the moment one side saves again. That is exactly the "гаснет ... при новом сохранении"
 * requirement, and it is a property of the state machine rather than of the UI.
 *
 * <p><b>One line per side, one line for the pair.</b> {@link #take()} answers what the caller owes
 * the feed: the side whose save <em>opened</em> the round gets its own line, and the save that
 * <em>completes</em> it produces the "оба сохранились" line instead of a second "you saved" — the
 * pair line already says it, and three lines for one save pair is noise a player learns to ignore.
 *
 * <p><b>Duplicates.</b> {@code SAVE_STATUS} rides the reliable one-shot path, so a copy can be
 * delivered twice across a socket replacement. Each message carries the sender's monotonic
 * {@code saveSeq}; anything not greater than the last accepted sequence is dropped, which keeps a
 * replay from completing a round the local side has not actually saved in.
 */
public final class CoopSaveStatus {

    /**
     * How long the "оба сохранились" row stays on the HUD after the pair completes.
     *
     * <p>Five minutes: long enough that a player who reads the line, walks away and comes back still
     * finds it, short enough that it is gone before the next save pair makes it stale. The row is a
     * transient confirmation, not a status — the durable answer is in the feed and the intel log.
     */
    public static final long HUD_VISIBLE_MILLIS = 300_000L;

    /** Reason carried for a save this side performed without a host checkpoint behind it. */
    public static final String REASON_LOCAL_SAVE = "local save";

    /**
     * How far apart the two saves of a round have to be before the second one also gets its own feed
     * line. The ordinary pair — a host save and the guest's autosave it ordered — completes in a few
     * seconds, and three lines for one event is noise; but a guest whose save waited minutes behind an
     * open screen is a different story, and its player should see that their half landed too.
     */
    public static final long SIDE_LINE_GAP_MILLIS = 15_000L;

    private long localSaveSeq;
    private long lastRemoteSeq;
    private long localSavedAtMillis;
    private long remoteSavedAtMillis;
    private long bothSavedAtMillis;

    /** Saves observed since the current round opened; the round completes when both are set. */
    private boolean localInRound;
    private boolean remoteInRound;

    /** Announcements owed to the feed, consumed by {@link #take()}. */
    private boolean pendingLocalLine;
    private boolean pendingPartnerLine;
    private boolean pendingBothLine;

    /** What the caller owes the feed after the notes it just made, oldest first. */
    public record Announcement(boolean localLine, boolean partnerLine, boolean bothLine) {
        /** Nothing to say. */
        public static final Announcement NONE = new Announcement(false, false, false);

        public boolean any() {
            return localLine || partnerLine || bothLine;
        }
    }

    /**
     * The read-only state the HUD and the intel page render. {@code bothSaved()} is the round
     * itself; {@code bothVisible} adds the five-minute fade.
     */
    public record View(boolean localSaved, boolean remoteSaved, long localSavedAtMillis,
                       long remoteSavedAtMillis, long bothSavedAtMillis,
                       long localTotal, long remoteTotal) {

        /** Both sides have saved in the current round. */
        public boolean bothSaved() {
            return localSaved && remoteSaved;
        }

        /** This side saved and the partner has not — the "waiting" row. */
        public boolean waitingForPartner() {
            return localSaved && !remoteSaved;
        }

        /** The partner saved and this side has not — the other "waiting" row. */
        public boolean waitingForLocal() {
            return remoteSaved && !localSaved;
        }

        /** True while the "оба сохранились" row should still be drawn. */
        public boolean bothVisible(long nowMillis) {
            return bothSaved() && bothSavedAtMillis > 0L
                    && nowMillis >= bothSavedAtMillis
                    && nowMillis - bothSavedAtMillis < HUD_VISIBLE_MILLIS;
        }
    }

    /**
     * This side just completed a save. Opens a round when the last one is already complete.
     *
     * @return the sender's monotonic save sequence, which is what the peer deduplicates on
     */
    public long noteLocalSave(long nowMillis) {
        if (localInRound && remoteInRound) {
            startNewRound();
        }
        localInRound = true;
        localSavedAtMillis = nowMillis;
        localSaveSeq++;
        if (remoteInRound) {
            bothSavedAtMillis = nowMillis;
            pendingBothLine = true;
            if (nowMillis - remoteSavedAtMillis >= SIDE_LINE_GAP_MILLIS) {
                pendingLocalLine = true;
            }
        } else {
            pendingLocalLine = true;
        }
        return localSaveSeq;
    }

    /**
     * The partner reported a completed save.
     *
     * @return true when the report was new; false for a replay or an out-of-order copy, which must
     *         not be able to complete a round
     */
    public boolean noteRemoteSave(long remoteSeq, long nowMillis) {
        if (remoteSeq <= lastRemoteSeq) {
            return false;
        }
        lastRemoteSeq = remoteSeq;
        if (localInRound && remoteInRound) {
            startNewRound();
        }
        remoteInRound = true;
        remoteSavedAtMillis = nowMillis;
        if (localInRound) {
            bothSavedAtMillis = nowMillis;
            pendingBothLine = true;
            if (nowMillis - localSavedAtMillis >= SIDE_LINE_GAP_MILLIS) {
                pendingPartnerLine = true;
            }
        } else {
            pendingPartnerLine = true;
        }
        return true;
    }

    /** Consumes the announcements owed so far. Safe to call when nothing is pending. */
    public Announcement take() {
        Announcement announcement =
                new Announcement(pendingLocalLine, pendingPartnerLine, pendingBothLine);
        pendingLocalLine = false;
        pendingPartnerLine = false;
        pendingBothLine = false;
        return announcement;
    }

    /** The state the UI renders. Never null. */
    public View view() {
        return new View(localInRound, remoteInRound, localSavedAtMillis, remoteSavedAtMillis,
                bothSavedAtMillis, localSaveSeq, lastRemoteSeq);
    }

    /** Forgets everything, including the duplicate history (session start / teardown). */
    public void reset() {
        localSaveSeq = 0L;
        lastRemoteSeq = 0L;
        localSavedAtMillis = 0L;
        remoteSavedAtMillis = 0L;
        bothSavedAtMillis = 0L;
        localInRound = false;
        remoteInRound = false;
        pendingLocalLine = false;
        pendingPartnerLine = false;
        pendingBothLine = false;
    }

    private void startNewRound() {
        localInRound = false;
        remoteInRound = false;
        bothSavedAtMillis = 0L;
    }

    // ---- text ------------------------------------------------------------------------------------

    /**
     * The HUD row. Empty when there is nothing to say, which is the case before the first save of the
     * session and after the pair row has faded.
     *
     * <p>{@code Оба сохранились — можно выходить} while the round is complete and fresh; otherwise
     * which side is still missing, so a player who is about to quit knows to press F5 rather than
     * guessing.
     */
    public static String hudLine(View view, long nowMillis, String separator) {
        if (view == null) {
            return "";
        }
        if (view.bothVisible(nowMillis)) {
            return CoopUiLang.tr("Both saved - safe to quit", "Оба сохранились — можно выходить");
        }
        String sep = separator == null || separator.isBlank() ? " · " : separator;
        if (view.waitingForPartner()) {
            return CoopUiLang.tr("Save: you saved", "Сейв: вы сохранились") + sep
                    + CoopUiLang.tr("waiting for partner", "ждём напарника");
        }
        if (view.waitingForLocal()) {
            return CoopUiLang.tr("Save: partner saved", "Сейв: напарник сохранился") + sep
                    + CoopUiLang.tr("waiting for yours", "ждём ваш");
        }
        return "";
    }

    /** Feed line for this side's save, posted only when it opens a round. */
    public static String feedLocalLine() {
        return CoopUiLang.tr("Co-op: you saved. Waiting for your partner.",
                "Кооп: вы сохранились. Ждём напарника.");
    }

    /** Feed line for the partner's save, posted only when it opens a round. */
    public static String feedPartnerLine(String partnerName) {
        String name = partnerName == null || partnerName.isBlank()
                ? CoopUiLang.tr("Your partner", "Напарник") : partnerName.trim();
        return CoopUiLang.tr("Co-op: " + name + " saved. Waiting for yours.",
                "Кооп: напарник сохранился (" + name + "). Ждём ваш сейв.");
    }

    /** The line the whole feature exists for. Posted once per completed round. */
    public static String feedBothLine() {
        return CoopUiLang.tr("Both saved - safe to quit", "Оба сохранились — можно выходить");
    }
}
