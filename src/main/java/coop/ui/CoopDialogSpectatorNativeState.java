package coop.ui;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.OptionPanelAPI;

/**
 * R6.1: the rules for showing a <em>vanilla</em> observation window at the partner's dialog target,
 * and the one write that makes it read-only — replacing the option panel with a single "Close".
 *
 * <p><b>Why a native window at all.</b> {@link CoopDialogSpectatorPlugin} draws its own reproduction
 * of the conversation: paragraphs and a list of option labels. That is enough to follow a bar
 * conversation, but everything the engine draws itself — planet and station visuals, portraits, ship
 * rows with hull icons — came out as plain names. Opening the real dialog against the same target on
 * this side gives the engine's own rendering with no new drawing code.
 *
 * <p><b>Why not for fleets.</b> A fleet target is the one case that cannot be opened natively without
 * changing the observer's world before a single option is clicked: the engine's picker lands on
 * {@code FleetInteractionDialogPluginImpl}, whose {@code init()} creates a {@code BattleAPI} between
 * the local player fleet and the target and calls {@code pullInNearbyFleets()}, which does
 * {@code battle.join(playerFleet)} — the observer would be in a battle they never chose, and in co-op
 * that is a live combat state the pump reacts to. So a fleet target is refused here and the caller
 * falls back to the safe reproduced window. See {@link Refusal#FLEET_ENCOUNTER_UNSAFE}.
 *
 * <p><b>What a station or entity target opens.</b> {@code CoreCampaignPluginImpl.pickInteractionDialogPlugin}
 * sends anything with a market, or with the {@code station} / {@code gate} / {@code objective} /
 * {@code has_interaction_dialog} tag, to {@code RuleBasedInteractionDialogPluginImpl}; planets without a
 * market go to the static planet dialog. A rules-driven dialog fires its {@code OpenDialog} trigger in
 * {@code init()} — the same rule run that happens when the observer opens that object themselves — so
 * the world-facing actions it can produce (trade, undock, jump, engage) are all option-driven and are
 * exactly what the read-only wrapper removes. Nothing option-less in that path mutates the campaign.
 *
 * <p><b>Why the option panel is re-checked every frame.</b> The vanilla plugin keeps a reference to
 * the option panel and rebuilds it whenever its own state changes ({@code clearOptions()} then
 * {@code addOption(...)}), not only in {@code init}. Blanking it once at open time would therefore
 * leave the next page's options pressable. {@link #enforceReadOnlyOptions} is called after every
 * delegated {@code advance()} and only rebuilds when it can prove the panel is not already clean
 * (our option present <em>and</em> exactly one button in the panel), so a steady frame costs one map
 * size read rather than a full option-panel rebuild.
 *
 * <p>Pure and engine-free apart from the two UI interfaces it is handed: the decision and the option
 * replacement are both unit-testable with proxies.
 */
public final class CoopDialogSpectatorNativeState {

    /** What the speaker's dialog is pointed at, as far as this side can name it. */
    public enum TargetKind {
        /** No interaction target (rule-based dialogs, quests, intel boxes). */
        NONE,
        /** The speaker's own player fleet — their mirror here. */
        PLAYER_FLEET,
        /** An NPC fleet, identified by its co-op fleet id when it has one. */
        NPC_FLEET,
        /** A station / colony market. */
        MARKET,
        /** Any other campaign entity: planet, jump point, ruin, derelict. */
        ENTITY;

        public static TargetKind fromWire(String wire) {
            if (wire == null || wire.isBlank()) {
                return NONE;
            }
            for (TargetKind kind : values()) {
                if (kind.name().equalsIgnoreCase(wire.trim())) {
                    return kind;
                }
            }
            return NONE;
        }
    }

    /**
     * A target as it travels to the observer.
     *
     * @param kind what it is
     * @param id   shared identity this side can resolve ({@code CoopEntityIds.keyOf}), or the co-op
     *             fleet id for an NPC fleet; empty when the kind carries all the information
     */
    public record TargetRef(TargetKind kind, String id) {

        public static final TargetRef NONE = new TargetRef(TargetKind.NONE, "");

        public TargetRef {
            kind = kind == null ? TargetKind.NONE : kind;
            id = id == null ? "" : id.trim();
        }

        public boolean isFleet() {
            return kind == TargetKind.PLAYER_FLEET || kind == TargetKind.NPC_FLEET;
        }
    }

    /** Why a native window was or was not opened. */
    public enum Refusal {
        /** A vanilla window can be opened and made read-only. */
        ALLOWED,
        /** The speaker's dialog has no world target at all. */
        NO_TARGET,
        /** The target is a fleet; opening it natively starts a battle (see the class comment). */
        FLEET_ENCOUNTER_UNSAFE,
        /** The speaker is in a core tab (trade / fleet / refit / comm), not a dialog. */
        NOT_A_DIALOG_VIEW,
        /** The target was identified but has no counterpart on this side. */
        UNRESOLVED
    }

    public record Decision(boolean nativeAllowed, Refusal refusal) {

        public static Decision allow() {
            return new Decision(true, Refusal.ALLOWED);
        }

        public static Decision refuse(Refusal refusal) {
            return new Decision(false, refusal);
        }
    }

    /** The label of the optional second option a native station window carries (R6.4). */
    public static String partnerFleetOptionLabel() {
        return CoopUiLang.tr("Show Partner's Fleet", "Показать флот напарника");
    }

    /**
     * The id of the optional second option a native station window carries (R6.4). Deliberately
     * distinct from the close id, because the wrapper answers the two differently and never forwards
     * either to the vanilla plugin.
     */
    public static final String OPTION_PARTNER_FLEET_ID = "spectator.option.partnerfleet";

    private CoopDialogSpectatorNativeState() {
    }

    /**
     * The one gate: may this side show the partner's dialog target natively?
     *
     * @param viewMode        the speaker's {@code viewMode} from the sync payload
     * @param target          the target descriptor from the sync payload ({@code null} = none)
     * @param resolvesLocally whether the caller already found the target in this campaign
     */
    public static Decision decide(String viewMode, TargetRef target, boolean resolvesLocally) {
        if (target == null || target.kind() == TargetKind.NONE) {
            return Decision.refuse(Refusal.NO_TARGET);
        }
        if (target.isFleet()) {
            // FleetInteractionDialogPluginImpl.init() creates a BattleAPI and joins the local player
            // fleet to it; nothing in that path is optional.
            return Decision.refuse(Refusal.FLEET_ENCOUNTER_UNSAFE);
        }
        if (!"DIALOG".equals(viewMode == null ? "DIALOG" : viewMode)) {
            return Decision.refuse(Refusal.NOT_A_DIALOG_VIEW);
        }
        if (target.id().isEmpty() || !resolvesLocally) {
            return Decision.refuse(Refusal.UNRESOLVED);
        }
        return Decision.allow();
    }

    /**
     * Replaces whatever is on the option panel with the single observation-window "Close" option.
     *
     * <p>Safe to call every frame: when the panel provably holds only our option ({@code hasOption}
     * true and the engine reports exactly one button) it only re-arms the Escape binding and touches
     * nothing else. Every other state — the vanilla plugin added its next page, the panel was rebuilt
     * empty, the option list was cleared by a transition — is repaired wholesale.
     *
     * @param options          the live dialog's option panel
     * @param dialog           the live dialog, for the Escape binding
     * @param shownOptionCount how many option buttons the panel currently holds, or a negative value
     *                         when the caller cannot tell (headless, unknown engine build); a negative
     *                         value is treated as "not provably clean", i.e. it rebuilds
     * @param closeLabel       localized label for the close option
     * @return true when the panel was rebuilt this call
     */
    public static boolean enforceReadOnlyOptions(OptionPanelAPI options, InteractionDialogAPI dialog,
                                                 int shownOptionCount, String closeLabel) {
        return enforceReadOnlyOptions(options, dialog, shownOptionCount, closeLabel, false);
    }

    /**
     * As above, with the R6.4 optional "Show Partner's Fleet" row.
     *
     * <p>The second option is still ours: pressing it runs a pump callback that closes this window and
     * opens the partner's cards, and it is never forwarded to the vanilla plugin. It exists only while
     * the pump says a partner mirror is actually in this system, so the window never offers a row that
     * would do nothing.
     *
     * @param withPartnerFleet whether the partner-fleet option belongs on the panel this frame
     */
    public static boolean enforceReadOnlyOptions(OptionPanelAPI options, InteractionDialogAPI dialog,
                                                 int shownOptionCount, String closeLabel,
                                                 boolean withPartnerFleet) {
        if (options == null) {
            return false;
        }
        String label = closeLabel == null || closeLabel.isBlank()
                ? CoopDialogSpectatorPlugin.closeOptionLabel() : closeLabel;
        int expected = withPartnerFleet ? 2 : 1;
        boolean hasClose;
        try {
            hasClose = options.hasOption(CoopDialogSpectatorPlugin.OPTION_CLOSE_ID);
        } catch (Throwable ex) {
            hasClose = false;
        }
        boolean hasPartnerFleet = true;
        if (withPartnerFleet) {
            try {
                hasPartnerFleet = options.hasOption(OPTION_PARTNER_FLEET_ID);
            } catch (Throwable ex) {
                hasPartnerFleet = false;
            }
        }
        if (hasClose && hasPartnerFleet && shownOptionCount == expected) {
            armEscape(dialog, label);
            return false;
        }
        try {
            options.clearOptions();
            if (withPartnerFleet) {
                options.addOption(partnerFleetOptionLabel(), OPTION_PARTNER_FLEET_ID);
                options.setEnabled(OPTION_PARTNER_FLEET_ID, true);
            }
            options.addOption(label, CoopDialogSpectatorPlugin.OPTION_CLOSE_ID);
            options.setEnabled(CoopDialogSpectatorPlugin.OPTION_CLOSE_ID, true);
        } catch (Throwable ex) {
            return false;
        }
        armEscape(dialog, label);
        return true;
    }

    private static void armEscape(InteractionDialogAPI dialog, String label) {
        if (dialog == null) {
            return;
        }
        try {
            dialog.setOptionOnEscape(label, CoopDialogSpectatorPlugin.OPTION_CLOSE_ID);
        } catch (Throwable ignored) {
            // A dialog that refuses the binding still closes from the option itself.
        }
    }
}
