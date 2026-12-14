package coop.ui;

/**
 * How long a dialog with an empty option panel may stand before it is worth a log line.
 *
 * <p>Live test (0.6.9): the guest docked while the host was in hyperspace, and the client closed its
 * own trade window a second and a half later with "окно было без действий". The window was not stuck -
 * the market gate holds the trade options shut until the host's {@code MARKET_SNAPSHOT} lands, and that
 * gate allows itself five seconds. A guard on a shorter timer turns a designed wait into a lost market.
 *
 * <p>So: never close while a snapshot is outstanding, and give the engine longer than any legitimate
 * wait before concluding the dialog is broken.
 *
 * <p>Live test 0.7.0-exp.5/exp.6: the second player opened Trade while the first was trading, and
 * the guard reported the dock dialog empty (and in exp.5 closed it, taking the trade screen with
 * it). Vanilla's {@code OpenCoreTab.execute} clears the dock dialog's option panel before showing
 * the Trade/Fleet/Refit core UI; the dialog stays {@code getCurrentInteractionDialog()} and only
 * repopulates its options in {@code coreUIDismissed} ({@code FireAll PopulateOptions}). A core tab
 * being open is therefore the normal reason for an empty dock-dialog option panel, not a broken
 * window, and must never be reported as one.
 */
public final class CoopEmptyDialogPolicy {

    /**
     * How long a dialog may sit with no options before the guard reports it. Must be longer than the
     * market gate's budget ({@code CoopMarketSyncGate.TIMEOUT_MILLIS} = 5000), or the guard fires
     * inside a normal wait.
     */
    public static final long GRACE_MILLIS = 6_000L;

    private CoopEmptyDialogPolicy() {
    }

    /**
     * Whether a dialog that is sitting with an empty option panel should be logged (and nothing else).
     *
     * <p>Live test 0.7.0-exp.5: the second player opened a trade window while the first was trading,
     * and the client closed it with "Окно было без действий — закрыл". The window was the player's
     * own, opened on purpose; the client has no business dismissing it. The guard that did that was
     * a leftover from the 0.6.3 claim lock (a claim used to block the dialog and leave it empty) -
     * the claim is informational now, and every case the guard has ever fired on has been a normal
     * wait or a screen the player was about to use.
     *
     * <p>So the timer only writes a line to the log. Closing stays with the player (ESC) and with
     * vanilla.
     *
     * @param hasOptions        the panel has at least one option (nothing to report)
     * @param gatePending       a market snapshot is outstanding for the open dialog
     * @param coreTabOpen       a vanilla core UI tab (Trade/Fleet/Refit/...) is open
     * @param emptyForMillis    how long this dialog has been empty, in the same clock as the caller
     * @return true when the caller should log the empty dialog once
     */
    public static boolean shouldReport(boolean hasOptions, boolean gatePending, boolean coreTabOpen,
                                       long emptyForMillis) {
        if (hasOptions || gatePending || coreTabOpen) {
            return false;
        }
        return emptyForMillis >= GRACE_MILLIS;
    }

    /**
     * Compatibility overload for callers that have already folded the core-tab case out of the
     * answer. Same rules as the four-argument form with no core tab open.
     */
    public static boolean shouldReport(boolean hasOptions, boolean gatePending, long emptyForMillis) {
        return shouldReport(hasOptions, gatePending, false, emptyForMillis);
    }
}
