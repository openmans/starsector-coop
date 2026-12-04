package coop.ui;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.util.Misc;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * R5: the host's side of starting a PvP arena.
 *
 * <p>Two radio lists over the player's own combat hulls: the ship the host flies, and the ship the
 * guest flies. "Start" sends the invitation; the arena itself opens only after the guest accepts, so
 * this dialog never starts a battle on its own.
 *
 * <p>Everything is engine-free except the dialog plumbing, and the hull list is handed in as records,
 * so the choice logic (which hulls are offered, what the labels say) is unit-testable without a game.
 * The player's own fleet is only read; no member is mutated, and the arena builds fresh copies.
 */
public final class CoopPvpSetupDialogPlugin implements InteractionDialogPlugin, CoopDismissableDialog {

    /** One hull the host can put in the arena. {@code variantId} is what the arena copies. */
    public record HullChoice(String memberId, String name, String variantId, boolean flagship) {

        public HullChoice {
            memberId = trim(memberId);
            name = trim(name);
            variantId = trim(variantId);
        }

        public boolean isValid() {
            return !memberId.isEmpty() && !variantId.isEmpty();
        }

        public String label() {
            String clean = name.isEmpty() ? variantId : name;
            return flagship ? clean + " (flagship)" : clean;
        }

        private static String trim(String value) {
            return value == null ? "" : value.trim();
        }
    }

    /** What a click means. Records compare by value, and the option panel hands them back verbatim. */
    public record Pick(int slot, String memberId) {

        public Pick {
            // A negative slot is a disabled heading, never a pick; it must not be clamped into the
            // host slot or the heading would select a ship when pressed.
            memberId = memberId == null ? "" : memberId.trim();
        }
    }

    /** Start: the two hulls the arena is built with. */
    public static final Object START = new Object() {
        @Override
        public String toString() {
            return "pvp-start";
        }
    };

    /** Cancel: nothing is sent. */
    public static final Object CANCEL = new Object() {
        @Override
        public String toString() {
            return "pvp-cancel";
        }
    };

    /** Slot 0 is the host's ship, slot 1 the guest's. */
    public static final int SLOT_HOST = 0;
    public static final int SLOT_GUEST = 1;

    private final List<HullChoice> hulls;
    private final String guestName;
    private final BiConsumer<HullChoice, HullChoice> onStart;
    private final Runnable onCancel;
    private InteractionDialogAPI dialog;
    private OptionPanelAPI options;
    private HullChoice hostChoice;
    private HullChoice guestChoice;

    public CoopPvpSetupDialogPlugin(List<HullChoice> hulls, String guestName,
                                    BiConsumer<HullChoice, HullChoice> onStart) {
        this(hulls, guestName, onStart, () -> { });
    }

    public CoopPvpSetupDialogPlugin(List<HullChoice> hulls, String guestName,
                                    BiConsumer<HullChoice, HullChoice> onStart, Runnable onCancel) {
        this.hulls = hulls == null ? List.of() : List.copyOf(hulls);
        this.guestName = guestName == null ? "" : guestName.trim();
        this.onStart = Objects.requireNonNull(onStart, "onStart");
        this.onCancel = onCancel == null ? () -> { } : onCancel;
        this.hostChoice = firstUsable(this.hulls);
        this.guestChoice = firstUsable(this.hulls);
    }

    @Override
    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        TextPanelAPI text = dialog.getTextPanel();
        OptionPanelAPI opts = dialog.getOptionPanel();
        this.options = opts;
        text.clear();
        opts.clearOptions();

        text.addPara(CoopUiLang.tr("PvP duel", "PvP-бой"), Misc.getHighlightColor());
        text.addPara(CoopUiLang.tr(
                "A training arena: you and %s fight from opposite sides of an empty map. Nothing"
                        + " about this battle touches either campaign - no losses, no salvage, no"
                        + " reputation, no save.",
                "Тренировочная арена: вы и %s сражаетесь по разные стороны пустой карты. Этот бой"
                        + " никак не влияет на кампанию - ни потерь, ни трофеев, ни репутации, ни"
                        + " сохранения."),
                Misc.getGrayColor(), guestName.isEmpty() ? CoopUiLang.tr("your guest", "ваш гость") : guestName);
        text.addPara(CoopUiLang.tr(
                "Pick your ship and the ship %s will fly, then send the invitation. The battle starts"
                        + " only if they accept.",
                "Выберите свой корабль и корабль, на котором полетит %s, затем отправьте приглашение."
                        + " Бой начнётся, только если гость согласится."),
                Misc.getGrayColor(), guestName.isEmpty() ? CoopUiLang.tr("your guest", "ваш гость") : guestName);

        renderPick(options, SLOT_HOST, hostChoice);
        renderPick(options, SLOT_GUEST, guestChoice);
        opts.addOption(CoopUiLang.tr("Send the invitation and start", "Отправить приглашение и начать"),
                START);
        opts.setEnabled(START, hostChoice != null && guestChoice != null);
        opts.addOption(CoopUiLang.tr("Cancel", "Отмена"), CANCEL);
    }

    /** One radio list: every usable hull, with the current pick marked. */
    private void renderPick(OptionPanelAPI opts, int slot, HullChoice selected) {
        String heading = slot == SLOT_HOST
                ? CoopUiLang.tr("Your ship:", "Ваш корабль:")
                : CoopUiLang.tr("The guest's ship:", "Корабль гостя:");
        opts.addOption(heading, new Pick(-1 - slot, ""));
        opts.setEnabled(new Pick(-1 - slot, ""), false);
        for (HullChoice hull : hulls) {
            if (!hull.isValid()) {
                continue;
            }
            boolean on = selected != null && selected.memberId().equals(hull.memberId());
            opts.addOption((on ? "[X] " : "[ ] ") + hull.label(), new Pick(slot, hull.memberId()));
        }
    }

    /** Re-renders both radio lists after a pick; never fatal (a closed panel is not an error). */
    private void refresh() {
        if (options == null) {
            return;
        }
        try {
            options.clearOptions();
            renderPick(options, SLOT_HOST, hostChoice);
            renderPick(options, SLOT_GUEST, guestChoice);
            options.addOption(CoopUiLang.tr("Send the invitation and start",
                    "Отправить приглашение и начать"), START);
            options.setEnabled(START, hostChoice != null && guestChoice != null);
            options.addOption(CoopUiLang.tr("Cancel", "Отмена"), CANCEL);
        } catch (RuntimeException | LinkageError ignored) {
            // Cosmetic only: the picks themselves are already recorded.
        }
    }

    @Override
    public void optionSelected(String optionText, Object optionData) {
        if (optionData instanceof Pick pick) {
            if (pick.slot() == SLOT_HOST) {
                hostChoice = byMemberId(pick.memberId());
            } else if (pick.slot() == SLOT_GUEST) {
                guestChoice = byMemberId(pick.memberId());
            } else {
                return; // a disabled heading
            }
            refresh();
            return;
        }
        if (START.equals(optionData) && hostChoice != null && guestChoice != null) {
            if (dialog != null) {
                dialog.dismiss();
            }
            onStart.accept(hostChoice, guestChoice);
            return;
        }
        if (CANCEL.equals(optionData)) {
            if (dialog != null) {
                dialog.dismiss();
            }
            onCancel.run();
        }
    }

    private HullChoice byMemberId(String memberId) {
        for (HullChoice hull : hulls) {
            if (hull.isValid() && hull.memberId().equals(memberId)) {
                return hull;
            }
        }
        return null;
    }

    /** The first hull worth offering: the flagship if it can fight, else the first warship. */
    static HullChoice firstUsable(List<HullChoice> hulls) {
        if (hulls == null) {
            return null;
        }
        HullChoice fallback = null;
        for (HullChoice hull : hulls) {
            if (hull == null || !hull.isValid()) {
                continue;
            }
            if (hull.flagship()) {
                return hull;
            }
            if (fallback == null) {
                fallback = hull;
            }
        }
        return fallback;
    }

    /** For tests: the current picks, host first. */
    public HullChoice hostChoice() {
        return hostChoice;
    }

    public HullChoice guestChoice() {
        return guestChoice;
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
    public String bridgeTitle() {
        return "CoopPvpSetup";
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
        return null;
    }

    @Override
    public Map<String, MemoryAPI> getMemoryMap() {
        return Map.of();
    }
}
