package coop.ui;

/**
 * Whether a dialog with an empty option panel is a softlock or a normal wait.
 *
 * <p>Live test (0.6.9): the guest docked while the host was in hyperspace, and the client closed its
 * own trade window a second and a half later with "окно было без действий". The window was not stuck -
 * the market gate holds the trade options shut until the host's {@code MARKET_SNAPSHOT} lands, and that
 * gate allows itself five seconds. A guard on a shorter timer turns a designed wait into a lost market.
 *
 * <p>So: never close while a snapshot is outstanding, and give the engine longer than any legitimate
 * wait before concluding the dialog is broken.
 */
public final class CoopEmptyDialogPolicy {

    /**
     * How long a dialog may sit with no options before the guard closes it. Must be longer than the
     * market gate's budget ({@code CoopMarketSyncGate.TIMEOUT_MILLIS} = 5000), or the guard fires
     * inside a normal wait.
     */
    public static final long GRACE_MILLIS = 6_000L;

    private CoopEmptyDialogPolicy() {
    }

    /**
     * @param hasOptions        the panel has at least one option (nothing to decide)
     * @param gatePending       a market snapshot is outstanding for the open dialog
     * @param emptyForMillis    how long this dialog has been empty, in the same clock as the caller
     * @return true when the dialog is genuinely stuck and must be dismissed
     */
    public static boolean shouldClose(boolean hasOptions, boolean gatePending, long emptyForMillis) {
        if (hasOptions || gatePending) {
            return false;
        }
        return emptyForMillis >= GRACE_MILLIS;
    }
}
