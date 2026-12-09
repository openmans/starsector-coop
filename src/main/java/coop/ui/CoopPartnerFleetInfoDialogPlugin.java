package coop.ui;

import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.VisualPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import coop.util.CoopLog;

import java.util.Map;

/**
 * R6.4: the interaction dialog that carries the engine's own fleet-info cards for the partner's
 * mirror.
 *
 * <p><b>Why a dialog at all.</b> {@code VisualPanelAPI} — and therefore
 * {@code showFleetInfo(String, CampaignFleetAPI, String, CampaignFleetAPI)} — only exists on an open
 * interaction dialog. There is no campaign-level visual panel to draw into, so showing the cards
 * means opening a dialog whose entire content is those cards.
 *
 * <p><b>Why not the engine's fleet-encounter dialog.</b>
 * {@code FleetInteractionDialogPluginImpl.init()} creates a {@code BattleAPI} between the local
 * player fleet and the target and pulls nearby fleets in; opening that against the partner's mirror
 * would put the observer into a battle they never chose. This plugin has no battle, no encounter and
 * no option besides Close, and it calls exactly one visual API: {@code showFleetInfo} with the
 * {@code other} fleet argument {@code null}. That overload is the passive card view — it cannot
 * create an engagement.
 *
 * <p><b>Read-only by construction.</b> The option panel this plugin builds itself holds a single
 * Close. Nothing is forwarded anywhere: the engine draws the card (hull icons, weapons, hullmods, CR)
 * and every click inside it is the card's own inspection behaviour, never a campaign action.
 *
 * <p><b>Closing.</b> Close, Escape, or the mirror dying. The pump's controller can also take it down
 * through {@link CoopDismissableDialog}, which is what a session teardown or a battle launch does.
 */
public final class CoopPartnerFleetInfoDialogPlugin
        implements InteractionDialogPlugin, CoopDismissableDialog {

    /** The single option; also the Escape binding. */
    static final String OPTION_CLOSE_ID = "coop.partnerFleet.close";

    private static final int MAX_DISMISS_ATTEMPTS = 6;
    private static final long DISMISS_RETRY_MILLIS = 250L;

    private final String title;
    private final String caption;
    private final Runnable onClosed;
    private CampaignFleetAPI fleet;

    private InteractionDialogAPI dialog;
    private boolean dismissed;
    private int dismissAttempts;
    private long nextDismissAttemptAtMillis;

    /**
     * @param title   the card header, normally the partner's name
     * @param fleet   the partner's mirror fleet to render; null is tolerated (the window then says so
     *                and only offers Close)
     * @param caption the one-line description under the header
     */
    public CoopPartnerFleetInfoDialogPlugin(String title, CampaignFleetAPI fleet, String caption) {
        this(title, fleet, caption, null);
    }

    /**
     * @param onClosed told exactly once when the window is off screen, so the pump can stop holding
     *                 it in its dialog controller; null is fine
     */
    public CoopPartnerFleetInfoDialogPlugin(String title, CampaignFleetAPI fleet, String caption,
                                            Runnable onClosed) {
        this.title = title == null || title.isBlank()
                ? CoopPartnerFleetCards.title(null) : title.trim();
        this.fleet = fleet;
        this.caption = caption == null ? "" : caption;
        this.onClosed = onClosed == null ? () -> { } : onClosed;
    }

    /** The header this dialog was built with; read by tests and by the pump's diagnostics. */
    public String title() {
        return title;
    }

    /** The fleet this dialog renders; may be null when the mirror vanished between lookup and open. */
    public CampaignFleetAPI fleet() {
        return fleet;
    }

    @Override
    public String bridgeTitle() {
        return "partner fleet cards: " + title;
    }

    @Override
    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        dismissed = false;
        showCards();
        renderOptions();
    }

    /**
     * The one engine call this class exists for. Separated from {@link #init} so the pump can rebuild
     * the visual after a resize without re-initialising the dialog, and so the failure mode is one
     * WARN and a Close-only window rather than a thrown dialog.
     */
    private void showCards() {
        if (dialog == null) {
            return;
        }
        if (fleet == null) {
            addTextLine(CoopPartnerFleetCards.noFleetLine());
            return;
        }
        try {
            VisualPanelAPI visual = dialog.getVisualPanel();
            if (visual == null) {
                return;
            }
            visual.showFleetInfo(title, fleet, caption, null);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopPartnerFleetInfoDialogPlugin.class,
                    "Coop could not draw the partner fleet cards for " + title, ex);
            addTextLine(CoopPartnerFleetCards.noFleetLine());
        }
    }

    private void renderOptions() {
        if (dialog == null) {
            return;
        }
        String closeLabel = closeOptionLabel();
        try {
            dialog.getOptionPanel().clearOptions();
            dialog.getOptionPanel().addOption(closeLabel, OPTION_CLOSE_ID);
            dialog.getOptionPanel().setEnabled(OPTION_CLOSE_ID, true);
            dialog.setOptionOnEscape(closeLabel, OPTION_CLOSE_ID);
        } catch (Throwable ex) {
            CoopLog.warn(CoopPartnerFleetInfoDialogPlugin.class,
                    "Coop partner fleet cards could not build their Close option", ex);
        }
    }

    /** The localized label of the always-present close option. */
    private static String closeOptionLabel() {
        return coop.ui.CoopUiLang.tr("Close (Esc)", "Закрыть (Esc)");
    }

    private void addTextLine(String line) {
        try {
            if (dialog.getTextPanel() != null) {
                dialog.getTextPanel().addParagraph(line);
            }
        } catch (Throwable ignored) {
            // The card failing to render already logged; the text line is cosmetic.
        }
    }

    @Override
    public void optionSelected(String optionText, Object optionData) {
        if (OPTION_CLOSE_ID.equals(optionData)) {
            close();
        }
    }

    @Override
    public void optionMousedOver(String optionText, Object optionData) {
    }

    @Override
    public void advance(float amount) {
        if (dismissed) {
            retryDismissIfStillOpen();
            return;
        }
        if (fleet == null) {
            return;
        }
        boolean gone;
        try {
            gone = !fleet.isAlive();
        } catch (RuntimeException | LinkageError ex) {
            gone = false;
        }
        if (gone) {
            // The mirror was disposed (session ended, location gate or a battle). A card of a fleet
            // that no longer exists is worse than no card: it would show stale numbers forever.
            close();
        }
    }

    @Override
    public void backFromEngagement(EngagementResultAPI battleResult) {
    }

    @Override
    public Object getContext() {
        return null;
    }

    @Override
    public Map<String, MemoryAPI> getMemoryMap() {
        return null;
    }

    /** Dismisses the window; idempotent and never throws. */
    @Override
    public void close() {
        if (dismissed) {
            return;
        }
        dismissed = true;
        fleet = null;
        InteractionDialogAPI open = dialog;
        if (open != null) {
            try {
                open.dismiss();
            } catch (Throwable ignored) {
                // Retried from advance(); the engine refuses a dismiss mid-transition.
            }
        }
        try {
            onClosed.run();
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopPartnerFleetInfoDialogPlugin.class,
                    "Coop partner fleet cards close callback failed", ex);
        }
    }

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
            // A quarter of a second away.
        }
    }
}
