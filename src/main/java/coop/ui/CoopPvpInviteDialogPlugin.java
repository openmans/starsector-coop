package coop.ui;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.util.Misc;
import coop.pvp.CoopPvpInvite;

import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * R5: the guest's side of a PvP invitation. Two answers, no third state: accept, or decline.
 *
 * <p>The prompt says who is asking, what both of you will fly and - the line that matters - that a
 * PvP arena is a training battle with no campaign consequence. Accepting sends the reply that the
 * host's ledger turns into a battle; declining sends a decline and leaves this player exactly where
 * they were. Closing the dialog without choosing counts as a decline, because a prompt that is gone
 * must never be a "yes" the guest never gave.
 */
public final class CoopPvpInviteDialogPlugin implements InteractionDialogPlugin, CoopDismissableDialog {

    /** ACCEPT / DECLINE, in the order the two buttons appear. */
    public static final Object ACCEPT = new Object() {
        @Override
        public String toString() {
            return "pvp-accept";
        }
    };

    public static final Object DECLINE = new Object() {
        @Override
        public String toString() {
            return "pvp-decline";
        }
    };

    private final CoopPvpInvite invite;
    private final String hostName;
    private final Consumer<Boolean> onDecision;
    private InteractionDialogAPI dialog;
    private boolean decided;

    public CoopPvpInviteDialogPlugin(CoopPvpInvite invite, String hostName,
                                     Consumer<Boolean> onDecision) {
        this.invite = Objects.requireNonNull(invite, "invite");
        this.hostName = hostName == null ? "" : hostName.trim();
        this.onDecision = Objects.requireNonNull(onDecision, "onDecision");
    }

    @Override
    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        TextPanelAPI text = dialog.getTextPanel();
        OptionPanelAPI opts = dialog.getOptionPanel();
        text.clear();
        opts.clearOptions();

        String host = hostName.isEmpty()
                ? CoopUiLang.tr("Your partner", "Ваш напарник") : hostName;
        text.addPara(CoopUiLang.tr("PvP duel invitation", "Приглашение на PvP-бой"),
                Misc.getHighlightColor());
        text.addPara(CoopUiLang.tr(host + " challenges you to a duel.", host + " вызывает вас на дуэль."),
                Misc.getHighlightColor(), host);
        text.addPara(CoopUiLang.tr(
                "Their ship: " + hullName(invite.hostShipName(), invite.hostShipVariantId())
                        + ". Your ship: " + hullName(invite.guestShipName(), invite.guestShipVariantId())
                        + ".",
                "Их корабль: " + hullName(invite.hostShipName(), invite.hostShipVariantId())
                        + ". Ваш корабль: " + hullName(invite.guestShipName(), invite.guestShipVariantId())
                        + "."),
                Misc.getTextColor());
        text.addPara(CoopUiLang.tr(
                "An empty arena, no campaign consequences: no losses, no salvage, no reputation,"
                        + " nothing saved. Refusing changes nothing.",
                "Пустая арена, без последствий для кампании: ни потерь, ни трофеев, ни репутации,"
                        + " ничего не сохраняется. Отказ ничего не меняет."),
                Misc.getGrayColor());

        opts.addOption(CoopUiLang.tr("Accept the duel", "Принять бой"), ACCEPT);
        opts.addOption(CoopUiLang.tr("Decline", "Отказаться"), DECLINE);
    }

    private static String hullName(String name, String variantId) {
        if (name != null && !name.isBlank()) {
            return name.trim();
        }
        return variantId == null || variantId.isBlank()
                ? CoopUiLang.tr("unknown hull", "неизвестный корпус") : variantId.trim();
    }

    @Override
    public void optionSelected(String optionText, Object optionData) {
        if (decided) {
            return;
        }
        decided = true;
        boolean accepted = ACCEPT.equals(optionData);
        if (dialog != null) {
            dialog.dismiss();
        }
        onDecision.accept(accepted);
    }

    /** A closed prompt is a declined one: the guest never said yes. */
    @Override
    public void close() {
        if (dialog != null) {
            try {
                dialog.dismiss();
            } catch (Throwable ignored) {
            }
        }
        if (!decided) {
            decided = true;
            onDecision.accept(false);
        }
    }

    @Override
    public String bridgeTitle() {
        return "CoopPvpInvite";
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
        return invite;
    }

    @Override
    public Map<String, MemoryAPI> getMemoryMap() {
        return Map.of();
    }
}
