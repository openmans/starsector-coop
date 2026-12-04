package coop.sandbox;

/**
 * R11: the rules that keep a sandbox from leaving a mark on either campaign.
 *
 * <p>A sandbox is a training battle by construction: its fleets are built in memory, its ships never
 * enter a star system, and "harmless" has to mean every campaign-facing consequence is switched off,
 * not merely unlikely. The predicates are gathered here so the pump has one decision point (the same
 * one the PvP arena uses) and the tests pin each answer:
 *
 * <ul>
 *   <li>no {@code BATTLE_BEGIN}/{@code BATTLE_END}/{@code BATTLE_RESULT} for the synthetic fight;</li>
 *   <li>no {@code CoopBattleResult}, so no reconciler, salvage, ship recovery, reputation or
 *       commission effects;</li>
 *   <li>no ally-loss report, no partner mirror deployment, no shared combat pause;</li>
 *   <li>no arena verdict on the last ship: a sandbox is a gun range, not a duel, and it ends only
 *       when a player leaves it.</li>
 * </ul>
 *
 * <p>Pure by construction: a boolean in, a boolean out.
 */
public final class CoopSandboxPolicy {

    private CoopSandboxPolicy() {
    }

    /** A sandbox is always a training battle. */
    public static boolean isTraining(boolean sandboxBattle) {
        return sandboxBattle;
    }

    /** The campaign battle lifecycle is for real engagements only. */
    public static boolean shouldRunCampaignBattleLifecycle(boolean trainingBattle) {
        return !trainingBattle;
    }

    /** A training battle must never build a {@code CoopBattleResult} for the reconciler. */
    public static boolean shouldBuildCampaignResult(boolean trainingBattle) {
        return !trainingBattle;
    }

    /** No ally-loss report: no campaign ship entered the arena. */
    public static boolean shouldReportAllyLosses(boolean trainingBattle) {
        return !trainingBattle;
    }

    /** No partner mirror deployment into the sandbox: the arena spawns its own hulls. */
    public static boolean shouldDeployPartnerMirrors(boolean trainingBattle) {
        return !trainingBattle;
    }

    /** A sandbox never holds the partner's campaign paused. */
    public static boolean shouldPausePartnerForCombat(boolean trainingBattle) {
        return !trainingBattle;
    }

    /** A sandbox has no verdict: losing every hull ends nothing but that hull. */
    public static boolean shouldDeclareResultOnLastShip() {
        return false;
    }

    /** Nothing this battle does may be written to a save: it is transient by construction. */
    public static boolean leavesSaveTraces(boolean trainingBattle) {
        return !trainingBattle;
    }

    /**
     * Whether a player may be seated on a hull of {@code team}. The player's own side is the only
     * one the engine can hand a cockpit on: an enemy hull is a target, and flipping it to the player
     * side first is a deliberate two-step, not a seat that silently changes sides.
     */
    public static boolean canSeatOnTeam(int team) {
        return team == CoopSandboxShip.TEAM_PLAYER;
    }

    /** Whether the host may offer the sandbox right now. */
    public static boolean mayOfferSandbox(boolean gameplaySessionLive, boolean hostConnected,
                                          boolean anyBattleRunning, boolean alreadyPending,
                                          int guestCount) {
        return gameplaySessionLive && hostConnected && !anyBattleRunning && !alreadyPending
                && guestCount == 1;
    }

    /** Whether an accepted invitation may start the arena. */
    public static boolean mayStartArena(boolean hostBattleRunning, boolean inviteAccepted,
                                        boolean guestConnected) {
        return guestConnected && inviteAccepted && !hostBattleRunning;
    }

    /** Whether a hull may be removed: a seated hull is never pulled out from under its pilot. */
    public static boolean canRemove(boolean seated) {
        return !seated;
    }

    /** Whether the team/AI toggles apply: they describe a hull nobody is flying. */
    public static boolean canConfigureHull(boolean seated) {
        return !seated;
    }
}
