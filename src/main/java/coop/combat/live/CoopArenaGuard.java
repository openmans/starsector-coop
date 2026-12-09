package coop.combat.live;

/**
 * The one question the battle bridge asks about every combat frame it is handed:
 * <em>is this my campaign battle, or an arena the mod started for the partner?</em>
 *
 * <p><b>Why this is not the session's flag.</b> The client arena is a real engine battle
 * ({@code ui.startBattle}) over two throwaway fleets, so every frame of it passes
 * {@code engine.isInCampaign()}. The only thing that used to keep it out of the campaign half of the
 * bridge was {@link CoopLiveCombatSession#isClientArenaActive()} - a session flag, not an engine
 * fact. Several paths end the session while the engine is still in that battle (an inbound
 * {@code BATTLE_END} that lands mid-combat, a dead link, the arena watchdog), and every frame in
 * between was then classified as a local campaign battle: a second {@code BATTLE_BEGIN} for the same
 * fight, a status stream and a battle result naming the arena's dummy fleet, and the player's fleet
 * counted as "in battle" twice - the "I entered with every ship and could summon the whole fleet
 * again" report.
 *
 * <p>The engine-side answer is the fleets themselves: {@link CoopArenaMarker} tags both throwaway
 * fleets, and {@code CombatEngineAPI.getContext()} still names them after the session is gone. This
 * class is the decision alone - no engine types, no state - so the whole table below is testable.
 */
public final class CoopArenaGuard {

    /** What the frame is, and what the bridge is allowed to do with it. */
    public enum Decision {
        /** A real campaign battle of this client's: announce it once. */
        ANNOUNCE("BEGIN"),
        /** The engine battle is an arena (tagged fleets, or the throwaway fleets' names). */
        SKIP_ARENA("IGNORED"),
        /** This battle has already been announced: a later frame must never become a second. */
        SKIP_ALREADY_ANNOUNCED("IGNORED"),
        /** Refit simulator, mission sim, title screen - never a campaign battle. */
        SKIP_NOT_A_CAMPAIGN_BATTLE("IGNORED");

        private final String outcome;

        Decision(String outcome) {
            this.outcome = outcome;
        }

        public boolean announces() {
            return this == ANNOUNCE;
        }

        /** The word the one-line combat-frame log ends with: {@code BEGIN} or {@code IGNORED}. */
        public String outcome() {
            return outcome;
        }
    }

    private CoopArenaGuard() {
    }

    /**
     * The table, in precedence order.
     *
     * @param arenaTagged       the frame's fleets carry {@link CoopArenaMarker#ARENA_FLEET_TAG}
     * @param arenaNamed        the frame's fleets carry a throwaway arena fleet's name
     * @param localBattleActive this client already announced a local battle
     * @param campaignBattle    {@code isInCampaign() && !isInCampaignSim() && !isSimulation()}
     */
    public static Decision shouldAnnounceLocalBattle(boolean arenaTagged, boolean arenaNamed,
                                                     boolean localBattleActive,
                                                     boolean campaignBattle) {
        // The arena first, and before "already announced": an arena frame is never a battle of this
        // client's, whether or not one is running (a reopened arena over a live battle is still the
        // arena, and its frames must not feed the status stream of the real fight either).
        if (arenaTagged || arenaNamed) {
            return Decision.SKIP_ARENA;
        }
        if (localBattleActive) {
            return Decision.SKIP_ALREADY_ANNOUNCED;
        }
        if (!campaignBattle) {
            return Decision.SKIP_NOT_A_CAMPAIGN_BATTLE;
        }
        return Decision.ANNOUNCE;
    }
}
