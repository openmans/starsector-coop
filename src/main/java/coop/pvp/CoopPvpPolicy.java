package coop.pvp;

/**
 * R5: the two rules that keep a PvP arena from leaving a mark on either campaign.
 *
 * <p>A PvP arena is a training battle: both sides fight in throwaway fleets that were never added to
 * a star system, so a destroyed hull is a hull that never existed in the campaign. That is only true
 * if every campaign-facing consequence is switched off, and "off" is decided here rather than
 * scattered across the pump:
 *
 * <ul>
 *   <li>no {@code BATTLE_BEGIN}/{@code BATTLE_END}/{@code BATTLE_RESULT} for the synthetic fight;</li>
 *   <li>no {@code CoopBattleResult}, so no reconciler, no salvage, no ship recovery and no
 *       reputation/commission effects;</li>
 *   <li>no ally-loss report, because neither side lost a campaign ship;</li>
 *   <li>no partner-mirror deployment into the arena (the guest's real fleet is not in this battle);</li>
 *   <li>no shared-combat pause: the other player's campaign must keep running while two people duel.</li>
 * </ul>
 *
 * <p>The predicates are the single decision point; the tests pin each of them. Pure by construction:
 * a boolean in, a boolean out.
 */
public final class CoopPvpPolicy {

    private CoopPvpPolicy() {
    }

    /** A PvP arena is always a training battle - it has no campaign goal and no campaign stake. */
    public static boolean isTraining(boolean pvpBattle) {
        return pvpBattle;
    }

    /** The campaign battle lifecycle (BATTLE_BEGIN/STATUS/END) is for real engagements only. */
    public static boolean shouldRunCampaignBattleLifecycle(boolean trainingBattle) {
        return !trainingBattle;
    }

    /** A training battle must never build a {@code CoopBattleResult} for the reconciler. */
    public static boolean shouldBuildCampaignResult(boolean trainingBattle) {
        return !trainingBattle;
    }

    /** No ally-loss report: the guest's real fleet never entered this battle. */
    public static boolean shouldReportAllyLosses(boolean trainingBattle) {
        return !trainingBattle;
    }

    /** No partner mirror deployment: the guest flies the hull this arena gave it, not its fleet. */
    public static boolean shouldDeployPartnerMirrors(boolean trainingBattle) {
        return !trainingBattle;
    }

    /** A training battle never holds the partner's campaign paused for combat. */
    public static boolean shouldPausePartnerForCombat(boolean trainingBattle) {
        return !trainingBattle;
    }

    /**
     * Whether a guest may be pulled into an arena. Two independent gates: the host must not already
     * be in a battle, and the guest must have said yes to this very invite.
     */
    public static boolean mayStartArena(boolean hostBattleRunning, boolean inviteAccepted,
                                        boolean guestConnected) {
        return guestConnected && inviteAccepted && !hostBattleRunning;
    }

    /**
     * Whether an arena may be launched from the host's current screen at all: the campaign must be
     * live and no session-level battle may be in progress. Deriving it instead of trusting the
     * button's enabled state keeps one truth source.
     */
    public static boolean mayOfferArena(boolean gameplaySessionLive, boolean hostConnected,
                                        boolean anyBattleRunning, boolean alreadyPending) {
        return gameplaySessionLive && hostConnected && !anyBattleRunning && !alreadyPending;
    }

    /** Nothing this battle does may be written to a save: it is transient by construction. */
    public static boolean leavesSaveTraces(boolean trainingBattle) {
        return !trainingBattle;
    }
}
