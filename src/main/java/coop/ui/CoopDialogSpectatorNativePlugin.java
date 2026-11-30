package coop.ui;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import coop.ambient.CoopDialogSpectatorBridge;
import coop.util.CoopLog;

import java.util.function.BooleanSupplier;

/**
 * R6.1: the vanilla dialog the observer is shown, wearing a read-only shell.
 *
 * <p>The engine's own plugin still draws everything — text, planet/station visual, market name — and
 * its own {@code advance()} still runs. This wrapper sits in the dialog's plugin slot (the engine's
 * {@code InteractionDialogAPI.setPlugin} only stores the reference) purely to:
 *
 * <ul>
 *   <li>keep the option panel at exactly one option, {@link CoopDialogSpectatorPlugin#OPTION_CLOSE_ID},
 *       after every delegated frame — the vanilla plugin rebuilds its options on every page change,
 *       so one blanking at open time is not enough; R6.4 adds at most one more, our own "Show
 *       Partner's Fleet", when the pump says a partner mirror is in this system;</li>
 *   <li>answer that option and Escape with a close, and never forward an option selection to the
 *       vanilla plugin — no purchase, sale, undock, engage or boarding can be triggered from here;</li>
 *   <li>close itself on the same three abandonment events as the reproduced window ({@link
 *       CoopDialogSpectatorState#shouldSpectatorClose}: speaker closed it, partner gone, no update
 *       for the TTL), with the same bounded dismiss retry.</li>
 * </ul>
 *
 * <p>{@link #init} does <b>not</b> re-initialise the vanilla plugin. The engine initialises it when it
 * builds the dialog, and its {@code init()} is not a no-op — re-running it appends the greeting text
 * again and restarts the encounter script, and for a fleet target it would rebuild the battle object.
 */
public final class CoopDialogSpectatorNativePlugin implements InteractionDialogPlugin, CoopDismissableDialog {

    /** Bounded retries of a dismiss the engine refused; mirrors the reproduced window's budget. */
    private static final int MAX_DISMISS_ATTEMPTS = 12;
    private static final long DISMISS_RETRY_MILLIS = 250L;

    private final InteractionDialogPlugin delegate;
    private final CoopDialogSpectatorState state;
    private final String dialogId;
    private final String speakerName;
    private final Runnable onClosed;
    private final BooleanSupplier partnerPresent;
    /**
     * R6.4: whether the partner's own fleet can be shown as cards right now, and what to do when the
     * extra option is pressed. Both null for a wrapper built without the R6.4 surface (the four-arg
     * behaviour of every earlier caller and test), in which case the panel is Close-only again.
     */
    private final BooleanSupplier partnerFleetAvailable;
    private final Runnable onShowPartnerFleet;

    private InteractionDialogAPI dialog;
    private boolean dismissed;
    private int dismissAttempts;
    private long nextDismissAttemptAtMillis;
    private boolean delegateFailureLogged;
    /** The own-fleet note is added once per window, not once per init() call. */
    private boolean ownFleetNoteAdded;

    /**
     * @param delegate       the engine plugin already initialised for this dialog
     * @param dialog         the live dialog (the wrapper must be able to police options even if the
     *                       engine never calls {@link #init} on the replacement plugin)
     * @param state          the shared spectator state — the source of every auto-close decision
     * @param dialogId       the remote dialog this window belongs to
     * @param speakerName    the partner's name, for the "minimized" feed line
     * @param partnerPresent whether the peer is still in the session
     * @param onClosed       told once when the window is off screen, so the pump can forget it
     */
    public CoopDialogSpectatorNativePlugin(InteractionDialogPlugin delegate,
                                           InteractionDialogAPI dialog,
                                           CoopDialogSpectatorState state,
                                           String dialogId,
                                           String speakerName,
                                           BooleanSupplier partnerPresent,
                                           Runnable onClosed) {
        this(delegate, dialog, state, dialogId, speakerName, partnerPresent, onClosed, null, null);
    }

    /**
     * R6.4: the same window, plus an optional "Show Partner's Fleet" option.
     *
     * @param partnerFleetAvailable true while the partner's mirror is in this system, so the extra
     *                              option is only offered when it would actually open a card
     * @param onShowPartnerFleet    what pressing it does; the pump closes this window and opens the
     *                              cards, and this window is never the one that forwards the press
     */
    public CoopDialogSpectatorNativePlugin(InteractionDialogPlugin delegate,
                                           InteractionDialogAPI dialog,
                                           CoopDialogSpectatorState state,
                                           String dialogId,
                                           String speakerName,
                                           BooleanSupplier partnerPresent,
                                           Runnable onClosed,
                                           BooleanSupplier partnerFleetAvailable,
                                           Runnable onShowPartnerFleet) {
        this.delegate = delegate;
        this.dialog = dialog;
        this.state = state == null ? new CoopDialogSpectatorState() : state;
        this.dialogId = dialogId == null ? "" : dialogId;
        this.speakerName = speakerName == null ? "" : speakerName.trim();
        this.partnerPresent = partnerPresent == null ? () -> true : partnerPresent;
        this.onClosed = onClosed == null ? () -> {} : onClosed;
        this.partnerFleetAvailable = partnerFleetAvailable;
        this.onShowPartnerFleet = onShowPartnerFleet;
        // The dialog is already on screen and the player may click within this frame: police the
        // options before anything else can happen.
        addOwnFleetNote();
        enforceOptions();
    }

    @Override
    public void init(InteractionDialogAPI dialog) {
        if (dialog != null) {
            this.dialog = dialog;
        }
        // Deliberately no delegate.init(): see the class comment.
        addOwnFleetNote();
        enforceOptions();
    }

    @Override
    public void advance(float amount) {
        if (dismissed) {
            retryDismissIfStillOpen();
            return;
        }
        CoopDialogSpectatorState.SyncPayload current = state.activeRemoteDialog();
        boolean sameDialog = current != null && dialogId.equals(current.dialogId());
        if (!sameDialog || state.shouldSpectatorClose(System.currentTimeMillis(), partnerPresent.getAsBoolean())) {
            dismissInternal(false);
            return;
        }
        try {
            delegate.advance(amount);
        } catch (RuntimeException | LinkageError ex) {
            if (!delegateFailureLogged) {
                delegateFailureLogged = true;
                CoopLog.warn(CoopDialogSpectatorNativePlugin.class,
                        "Vanilla dialog plugin threw while being watched; keeping the window read-only", ex);
            }
        }
        // After the delegate, never before: it is the delegate's advance() that may have put a new
        // page of options on the panel.
        enforceOptions();
    }

    /** Puts the observation window back to the read-only option set when it is not already there. */
    boolean enforceOptions() {
        if (dialog == null || dismissed) {
            return false;
        }
        int shown = CoopDialogSpectatorBridge.optionButtonCount(dialog.getOptionPanel());
        return CoopDialogSpectatorNativeState.enforceReadOnlyOptions(
                dialog.getOptionPanel(), dialog, shown, CoopDialogSpectatorPlugin.closeOptionLabel(),
                partnerFleetOptionActive());
    }

    /**
     * R6.4: whether the extra option is on the panel this frame. A supplier that throws reads as
     * "no": a missing row is recoverable, a broken one pins the option panel on the wrong page.
     */
    private boolean partnerFleetOptionActive() {
        if (partnerFleetAvailable == null || onShowPartnerFleet == null) {
            return false;
        }
        try {
            return partnerFleetAvailable.getAsBoolean();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * R6.4: one line in the vanilla window's own text panel saying whose ships the window's ships tab
     * belongs to. The station dialog's ship tab always reads the <em>local</em> player fleet — it is
     * the engine's own dialog, not a mirror of the partner's — so an observer who is told nothing
     * reasonably reads those hulls as the partner's. The line also names the key that opens the real
     * cards, because that is the next thing they will want.
     */
    private void addOwnFleetNote() {
        if (ownFleetNoteAdded || dialog == null) {
            return;
        }
        ownFleetNoteAdded = true;
        try {
            if (dialog.getTextPanel() != null) {
                dialog.getTextPanel().addParagraph(CoopUiLang.tr(
                        "The ships tab of this window is your own fleet; the partner's fleet opens"
                                + " with F9.",
                        "Вкладка кораблей в этом окне — ваш собственный флот; флот напарника"
                                + " открывается по F9."));
            }
        } catch (Throwable ex) {
            // Text is a courtesy here: a dialog whose panel refuses the paragraph still shows the
            // engine's cards, which is what the window is for.
            CoopLog.warn(CoopDialogSpectatorNativePlugin.class,
                    "Coop could not add the own-fleet note to the observation window", ex);
        }
    }

    /** Test read: whether this window has already been dismissed. */
    boolean isDismissedForTest() {
        return dismissed;
    }

    @Override
    public void optionSelected(String optionText, Object optionData) {
        if (CoopDialogSpectatorPlugin.OPTION_CLOSE_ID.equals(optionData)) {
            dismissInternal(true);
            return;
        }
        if (CoopDialogSpectatorNativeState.OPTION_PARTNER_FLEET_ID.equals(optionData)) {
            Runnable action = onShowPartnerFleet;
            if (action != null) {
                try {
                    // The pump closes this window itself only once it has somewhere to put the
                    // cards; if there is no mirror this window is left exactly as it was.
                    action.run();
                } catch (RuntimeException | LinkageError ex) {
                    CoopLog.warn(CoopDialogSpectatorNativePlugin.class,
                            "Coop could not open the partner fleet cards from the observation window", ex);
                }
            }
            if (!dismissed) {
                enforceOptions();
            }
        }
        // Anything else cannot be on the panel: enforceOptions() removed it. Never forward, because a
        // forwarded selection would be a purchase, a jump, an engage or a boarding action.
    }

    @Override
    public void optionMousedOver(String optionText, Object optionData) {
        // Hovering the vanilla plugin's rows would highlight options that are not on the panel.
    }

    @Override
    public void backFromEngagement(EngagementResultAPI battleResult) {
        try {
            delegate.backFromEngagement(battleResult);
        } catch (RuntimeException | LinkageError ignored) {
            // Nothing to restore; the window closes on the next abandonment event anyway.
        }
    }

    @Override
    public Object getContext() {
        return delegate.getContext();
    }

    @Override
    public java.util.Map<String, MemoryAPI> getMemoryMap() {
        return delegate.getMemoryMap();
    }

    @Override
    public String bridgeTitle() {
        return "native spectator: " + dialogId;
    }

    @Override
    public void close() {
        dismissInternal(false);
    }

    private void dismissInternal(boolean byUser) {
        if (dismissed) {
            return;
        }
        dismissed = true;
        if (byUser && !dialogId.isEmpty()) {
            state.markDismissedByUser(dialogId);
            String speaker = speakerName.isBlank()
                    ? CoopUiLang.tr("partner", "напарника") : speakerName;
            CoopFeed.post(
                    CoopUiLang.tr(
                            "Minimized dialog of \"" + speaker + "\" — press F6 or click the top banner to rejoin.",
                            "Диалог игрока «" + speaker + "» свёрнут — нажмите F6 или кнопку сверху экрана, чтобы вернуться."),
                    new java.awt.Color(110, 255, 165), CoopFeed.Severity.INFO);
        }
        if (dialog != null) {
            try {
                dialog.dismiss();
            } catch (Throwable ignored) {
                // Retried below; the engine refuses a dismiss in the middle of a transition.
            }
        }
        onClosed.run();
    }

    /** Same argument as the reproduced window's: a single refused dismiss must not pin the window. */
    private void retryDismissIfStillOpen() {
        if (dialog == null || dismissAttempts >= MAX_DISMISS_ATTEMPTS) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now < nextDismissAttemptAtMillis) {
            return;
        }
        dismissAttempts++;
        nextDismissAttemptAtMillis = now + DISMISS_RETRY_MILLIS;
        try {
            dialog.dismiss();
        } catch (Throwable ignored) {
            // The next attempt is a quarter of a second away.
        }
    }
}
