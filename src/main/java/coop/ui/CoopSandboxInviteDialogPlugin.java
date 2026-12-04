package coop.ui;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.util.Misc;
import coop.sandbox.CoopSandboxInvite;

import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * R11: the guest's side of a sandbox invitation.
 *
 * <p>Two answers, no third state. The prompt says who is asking and what the sandbox is - an empty
 * training arena where either player can create any hull and refit it on the fly, with no campaign
 * consequence - because "yes" here opens a battle on the guest's screen. Closing the prompt without
 * choosing counts as a decline: a prompt that is gone must never be a "yes" the guest never gave.
 *
 * <p>Native option panel, so it is driven by the keyboard and the mouse exactly like every other
 * Starsector dialog; every string is RU/EN through {@link CoopUiLang}.
 */
public final class CoopSandboxInviteDialogPlugin implements InteractionDialogPlugin,
        CoopDismissableDialog {

    public static final Object ACCEPT = new Object() {
        @Override
        public String toString() {
            return "sandbox-accept";
        }
    };

    public static final Object DECLINE = new Object() {
        @Override
        public String toString() {
            return "sandbox-decline";
        }
    };

    private final CoopSandboxInvite invite;
    private final String hostName;
    private final Consumer<Boolean> onDecision;
    private InteractionDialogAPI dialog;
    private boolean decided;

    public CoopSandboxInviteDialogPlugin(CoopSandboxInvite invite, String hostName,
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
        text.addPara(CoopUiLang.tr("Sandbox invitation", "Приглашение в песочницу"),
                Misc.getHighlightColor());
        text.addPara(CoopUiLang.tr(host + " invites you to a sandbox.",
                        host + " приглашает вас в песочницу."),
                Misc.getHighlightColor(), host);
        text.addPara(CoopUiLang.tr(
                "A training arena: create any hull in the game, change its fit on the fly, put a"
                        + " hull on the enemy side and test weapons, shields and weapon groups."
                        + " Nothing here touches either campaign - no losses, no salvage, no"
                        + " reputation, nothing saved.",
                "Тренировочный полигон: создавайте любой корпус игры, меняйте фит на лету, ставьте"
                        + " корабль противником и проверяйте оружие, щиты и группы. На кампанию это"
                        + " не влияет - ни потерь, ни трофеев, ни репутации, ничего не сохраняется."),
                Misc.getGrayColor());
        text.addPara(CoopUiLang.tr(
                "You can leave and rejoin at any time; the arena stays up while the host is in it.",
                "Можно выйти и вернуться в любой момент; арена живёт, пока в ней хост."),
                Misc.getGrayColor());

        opts.addOption(CoopUiLang.tr("Enter the sandbox", "Войти в песочницу"), ACCEPT);
        opts.addOption(CoopUiLang.tr("Decline", "Отказаться"), DECLINE);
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
        return "CoopSandboxInvite";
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
