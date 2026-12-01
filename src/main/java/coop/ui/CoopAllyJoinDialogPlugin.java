package coop.ui;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.util.Misc;
import coop.combat.CoopAllyDeployFilter.ShipScope;
import coop.combat.CoopAllyReinforceCoordinator.JoinChoice;
import coop.combat.CoopAllyReinforceCoordinator.JoinOffer;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * Interactive partner reinforcement prompt opened when a partner engages a hostile fleet within
 * {@code coop.allyJoinRange} (up to 3,000+ su). The player answers two questions:
 *
 * <ul>
 *   <li><b>How many ships.</b> {@link ShipScope#FLAGSHIP_ONLY} (the default) sends the one hull the
 *       player is flying — the answer for someone who meant to bring a single ship into a friend's
 *       battle, which is exactly the case the old prompt could not express. {@link
 *       ShipScope#WHOLE_FLEET} keeps the pre-0.4.5 behaviour of the whole combat fleet.</li>
 *   <li><b>How to join.</b> Direct ship piloting (live combat), an AI ally + observer arena, or
 *       decline.</li>
 * </ul>
 *
 * <p>The two ship-count options behave as radio buttons (the option panel has no checkbox): the
 * selected one carries {@code [X]}, the other {@code [ ]}, and selecting either rewrites both
 * labels without closing the dialog.
 */
public final class CoopAllyJoinDialogPlugin implements InteractionDialogPlugin, CoopDismissableDialog {

    /** The shipped default: one ship, because the fleet was never what the guest meant to risk. */
    public static final ShipScope DEFAULT_SCOPE = ShipScope.FLAGSHIP_ONLY;

    /** The two radio-style ship-count options, as option data. */
    enum ScopeOption {
        FLAGSHIP_ONLY(ShipScope.FLAGSHIP_ONLY),
        WHOLE_FLEET(ShipScope.WHOLE_FLEET);

        final ShipScope scope;

        ScopeOption(ShipScope scope) {
            this.scope = scope;
        }
    }

    private final JoinOffer offer;
    private final BiConsumer<JoinChoice, ShipScope> onDecision;
    /** The invited player's own name, so the prompt can say which side they are joining. */
    private final String localPlayerName;
    private InteractionDialogAPI dialog;
    private OptionPanelAPI options;
    private ShipScope scope = DEFAULT_SCOPE;
    private boolean decided;

    public CoopAllyJoinDialogPlugin(JoinOffer offer,
                                    BiConsumer<JoinChoice, ShipScope> onDecision) {
        this(offer, onDecision, "");
    }

    public CoopAllyJoinDialogPlugin(JoinOffer offer,
                                    BiConsumer<JoinChoice, ShipScope> onDecision,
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
        this.options = opts;
        text.clear();
        opts.clearOptions();

        List<String> lines = invitationLines(offer, localPlayerName);
        text.addPara(lines.get(0), Misc.getHighlightColor());
        // The three lines that answer "who is fighting, which side am I on, where am I": the player
        // name and the inviting side are highlighted so nobody has to work out whose battle this is.
        text.addPara(lines.get(1), Misc.getHighlightColor(), sideHighlights(offer, localPlayerName));
        text.addPara(lines.get(2), Misc.getHighlightColor(), sideHighlights(offer, localPlayerName));
        text.addPara(lines.get(3), Misc.getGrayColor());
        text.addPara(CoopUiLang.tr("How many of your ships should go into this battle?",
                "Сколько ваших кораблей отправить в этот бой?"), Misc.getGrayColor());
        text.addPara(CoopUiLang.tr(
                "Only the flagship sends the one ship you are flying right now. The whole combat"
                        + " fleet sends every warship; civilian hulls (freighters, tankers) stay in"
                        + " the campaign either way. Then pick how you join the fight.",
                "«Только флагман» — один корабль, на котором вы летите сейчас. «Весь боевой флот» —"
                        + " все боевые корабли; гражданские (грузовики, танкеры) в любом случае"
                        + " остаются в кампании. Затем выберите, как вы присоединитесь к бою."),
                Misc.getGrayColor());

        opts.addOption(scopeOptionLabel(ShipScope.FLAGSHIP_ONLY, scope), ScopeOption.FLAGSHIP_ONLY);
        opts.addOption(scopeOptionLabel(ShipScope.WHOLE_FLEET, scope), ScopeOption.WHOLE_FLEET);
        opts.addOption(joinOptionLabel(JoinChoice.JOIN_LIVE_COMBAT), JoinChoice.JOIN_LIVE_COMBAT);
        opts.addOption(joinOptionLabel(JoinChoice.JOIN_AI), JoinChoice.JOIN_AI);
        opts.addOption(CoopUiLang.tr("Decline (stay out of this battle)",
                "Отказаться (не участвовать в бою)"), JoinChoice.DECLINE);
        refreshOptionLabels();
    }

    /**
     * One ship-count option's label. {@code [X]} marks the current selection; the wording says
     * exactly what is sent, so nobody has to infer it from the join option below.
     */
    static String scopeOptionLabel(ShipScope optionScope, ShipScope selected) {
        String marker = optionScope == selected ? "[X] " : "[ ] ";
        String body = optionScope == ShipScope.FLAGSHIP_ONLY
                ? CoopUiLang.tr("Only the flagship — one ship, the one I fly",
                        "Только флагман — один корабль, на котором я летаю")
                : CoopUiLang.tr("Whole combat fleet — every warship",
                        "Весь боевой флот — все боевые корабли");
        return marker + body;
    }

    /** The join option's wording, which follows the ship-count selection. */
    static String joinOptionLabel(JoinChoice choice) {
        return switch (choice) {
            case JOIN_LIVE_COMBAT -> CoopUiLang.tr(
                    "Join and fly one of them yourself — live piloting",
                    "Присоединиться и лично пилотировать один из них — живой бой");
            case JOIN_AI -> CoopUiLang.tr(
                    "Send them as an AI ally and watch the battle as an observer",
                    "Отправить их как ИИ-союзника и смотреть бой наблюдателем");
            case DECLINE -> CoopUiLang.tr("Decline (stay out of this battle)",
                    "Отказаться (не участвовать в бою)");
        };
    }

    /** Rewrites the radio labels after a selection; never fatal (a closed panel is not an error). */
    private void refreshOptionLabels() {
        if (options == null) {
            return;
        }
        try {
            options.setOptionText(scopeOptionLabel(ShipScope.FLAGSHIP_ONLY, scope),
                    ScopeOption.FLAGSHIP_ONLY);
            options.setOptionText(scopeOptionLabel(ShipScope.WHOLE_FLEET, scope),
                    ScopeOption.WHOLE_FLEET);
            options.setOptionText(joinOptionLabel(JoinChoice.JOIN_LIVE_COMBAT),
                    JoinChoice.JOIN_LIVE_COMBAT);
            options.setOptionText(joinOptionLabel(JoinChoice.JOIN_AI), JoinChoice.JOIN_AI);
        } catch (RuntimeException | LinkageError ignored) {
            // The panel is cosmetic; the selection itself is already recorded.
        }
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
        if (optionData instanceof ScopeOption selection) {
            scope = selection.scope;
            refreshOptionLabels();
            return;
        }
        if (decided) {
            return;
        }
        decided = true;
        JoinChoice choice = (optionData instanceof JoinChoice c) ? c : JoinChoice.DECLINE;
        if (dialog != null) {
            dialog.dismiss();
        }
        onDecision.accept(choice, scope);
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
