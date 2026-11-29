package coop.ui;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.util.Misc;
import coop.combat.CoopAllyReinforceCoordinator.JoinChoice;
import coop.combat.CoopAllyReinforceCoordinator.JoinOffer;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Interactive partner reinforcement prompt opened when a partner engages a hostile fleet within
 * {@code coop.allyJoinRange} (up to 3,000+ su). Lets the player choose between:
 * <ul>
 *   <li>Tactical Map command mode (joins with fleet + auto-opens the live tactical map)</li>
 *   <li>Direct ship piloting (live combat, host-authoritative ships)</li>
 *   <li>AI ally only (joins with fleet, stays on campaign view)</li>
 *   <li>Decline (stay out of this battle)</li>
 * </ul>
 */
public final class CoopAllyJoinDialogPlugin implements InteractionDialogPlugin, CoopDismissableDialog {

    private final JoinOffer offer;
    private final Consumer<JoinChoice> onDecision;
    /** The invited player's own name, so the prompt can say which side they are joining. */
    private final String localPlayerName;
    private InteractionDialogAPI dialog;
    private boolean decided;

    public CoopAllyJoinDialogPlugin(JoinOffer offer, Consumer<JoinChoice> onDecision) {
        this(offer, onDecision, "");
    }

    public CoopAllyJoinDialogPlugin(JoinOffer offer, Consumer<JoinChoice> onDecision,
                                    String localPlayerName) {
        this.offer = Objects.requireNonNull(offer, "offer");
        this.onDecision = Objects.requireNonNull(onDecision, "onDecision");
        this.localPlayerName = localPlayerName == null ? "" : localPlayerName.trim();
    }

    @Override
    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        TextPanelAPI text = dialog.getTextPanel();
        OptionPanelAPI opts = dialog.getOptionPanel();
        text.clear();
        opts.clearOptions();

        List<String> lines = invitationLines(offer, localPlayerName);
        text.addPara(lines.get(0), Misc.getHighlightColor());
        // The three lines that answer "who is fighting, which side am I on, where am I": the player
        // name and the inviting side are highlighted so nobody has to work out whose battle this is.
        text.addPara(lines.get(1), Misc.getHighlightColor(), sideHighlights(offer, localPlayerName));
        text.addPara(lines.get(2), Misc.getHighlightColor(), sideHighlights(offer, localPlayerName));
        text.addPara(lines.get(3), Misc.getGrayColor());
        text.addPara(CoopUiLang.tr("Choose how your fleet should participate in this battle:",
                "Выберите, как ваш флот примет участие в этом бою:"), Misc.getGrayColor());
        text.addPara(CoopUiLang.tr(
                "Live piloting puts you in one ship: your other ships are flown by the AI on the"
                        + " fighting side. To command your own ships, take the Tactical Map option.",
                "Живое пилотирование — это один ваш корабль: остальными управляет ИИ на стороне"
                        + " боя. Чтобы командовать своими кораблями, выберите вариант с Тактической"
                        + " картой."), Misc.getGrayColor());

        opts.addOption(CoopUiLang.tr(
                "Fly one ship with your partner — live piloting (your fleet stays AI)",
                "Летать одним кораблём вместе с напарником — живое пилотирование"
                        + " (флотом управляет ИИ)"), JoinChoice.JOIN_LIVE_COMBAT);
        opts.addOption(CoopUiLang.tr("Send your fleet and open the Tactical Map (command your ships)",
                "Отправить флот и открыть Тактическую карту (командовать своими кораблями)"),
                JoinChoice.JOIN_TACTICAL);
        opts.addOption(CoopUiLang.tr("Send your fleet as an AI ally (no piloting)",
                "Отправить флот как ИИ-союзника (без пилотирования)"), JoinChoice.JOIN_AI);
        opts.addOption(CoopUiLang.tr("Decline (stay out of this battle)",
                "Отказаться (не участвовать в бою)"), JoinChoice.DECLINE);
    }


    /** The prompt's fixed lines: heading, the fight, the sides, the distance. */
    static List<String> invitationLines(JoinOffer offer, String localPlayerName) {
        String you = localPlayerName == null || localPlayerName.isBlank()
                ? CoopUiLang.tr("you", "ты") : localPlayerName.trim();
        String fighter = offer.fighterName();
        return List.of(
                CoopUiLang.tr("Partner Battle Reinforcement", "Подкрепление напарнику в бой"),
                CoopUiLang.tr(fighter + " is fighting " + offer.enemySummary() + ".",
                        fighter + " ведёт бой против " + offer.enemySummary() + "."),
                CoopUiLang.tr("You, " + you + ", would join " + fighter + "'s side as an ally.",
                        "Ты, " + you + ", вступаешь на стороне " + fighter + " как союзник."),
                CoopUiLang.tr(offer.distanceSu() + " su away.", "Дистанция: " + offer.distanceSu() + " su."));
    }

    /** Substrings to highlight: the player's own name and the side they would be fighting for. */
    static String[] sideHighlights(JoinOffer offer, String localPlayerName) {
        String you = localPlayerName == null ? "" : localPlayerName.trim();
        String fighter = offer.fighterName();
        return you.isEmpty() ? new String[] {fighter} : new String[] {you, fighter};
    }

    @Override
    public void optionSelected(String optionText, Object optionData) {
        if (decided) {
            return;
        }
        decided = true;
        JoinChoice choice = (optionData instanceof JoinChoice c) ? c : JoinChoice.DECLINE;
        if (dialog != null) {
            dialog.dismiss();
        }
        onDecision.accept(choice);
    }

    @Override
    public void close() {
        if (dialog != null) {
            try {
                dialog.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void optionMousedOver(String optionText, Object optionData) {
    }

    @Override
    public void advance(float amount) {
    }

    @Override
    public void backFromEngagement(EngagementResultAPI battleResult) {
    }

    @Override
    public Object getContext() {
        return offer;
    }

    @Override
    public Map<String, MemoryAPI> getMemoryMap() {
        return Map.of();
    }
}
