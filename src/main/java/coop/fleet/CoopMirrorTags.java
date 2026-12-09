package coop.fleet;

/**
 * The fleet memory keys that mark a campaign fleet as a co-op mirror: {@link #PLAYER_MIRROR_TAG} for
 * the partner's player-fleet mirror, and {@link #NPC_MIRROR_TAG} for an NPC fleet replicated from the
 * host, keyed by its coop fleet id. Every cleanup and suppression path that has to tell a mirror apart
 * from a real fleet — the orphan sweeper, the NPC suppressor, the threat watcher, the battle bridge,
 * the visibility probe — recognises a mirror by one of these two strings. A mistyped copy in any one
 * of those paths would make it silently skip or delete the wrong fleets, so this class is the one place
 * the literals are spelled.
 */
public final class CoopMirrorTags {

    public static final String PLAYER_MIRROR_TAG = "$coopMirrorFleet";
    /** Stable co-op playerId of the remote player represented by a player mirror fleet. */
    public static final String PLAYER_MIRROR_OWNER_ID = "$coopMirrorPlayerId";
    public static final String NPC_MIRROR_TAG = "$coopNpcFleetId";

    /**
     * Phase 33: whether the owner of the partner's mirror currently allows it to fight as an AI ally.
     * Written on every player-mirror apply from the owner's {@code coop_ally} toggle
     * ({@code CoopFleetMirror.applyPlayerMirrorPosture}) and read by the paths that hold only a
     * {@code CampaignFleetAPI} — the threat watcher's battle eject and the customs staging's shield
     * restore. An NPC mirror never carries it, so the absent-is-false reading is exactly the old
     * behaviour for everything that is not the partner's own fleet.
     */
    public static final String ALLY_ALLOWED_FLAG = "$coopAllyAllowed";

    /**
     * The owner's explicit decision about one <em>particular</em> engagement the mirror is in: set by
     * {@code CoopAllyReinforceCoordinator.joinMirrorIntoBattle} when the owner accepted an ally-join
     * offer (the encounter dialog's "join"), and cleared when that battle ends.
     *
     * <p>It exists because {@link #ALLY_ALLOWED_FLAG} is a standing availability and was being read as
     * consent for every fight the mirror was pulled into: vanilla then resolved the fight between two
     * AI fleets and the losses were applied to a fleet whose owner never chose anything. Absent means
     * "not decided", which is held — fleets engaged, no result — never simulated.
     */
    public static final String ENGAGEMENT_CONSENT_FLAG = "$coopEngagementConsent";


    private CoopMirrorTags() {
    }
}
