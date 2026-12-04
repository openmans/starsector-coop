package coop.pvp;

/**
 * R5: one PvP arena, as both machines must agree on it.
 *
 * <p>Two players, two teams, one hull each. The host is always team {@link #TEAM_A} and the guest
 * {@link #TEAM_B} (in the engine: side 0 and side 1), and the record is what travels inside
 * {@code COMBAT_INIT} so the guest's puppet arena knows which streamed hull is its own and which is
 * hostile.
 *
 * <p>Pure: no engine class, no clock, no file. Validation is in the compact constructor, so a setup
 * that could put both pilots on the same side cannot be built by accident - it is silently repaired
 * to the only sane two-side shape.
 *
 * @param arenaId            the invite id the arena was agreed under (for the logs)
 * @param hostPlayerId       the host's player id (the authority's own id)
 * @param guestPlayerId      the invited guest's player id
 * @param hostShipVariantId  variant the host flies (display/diagnostics; the engine seats by hull)
 * @param guestShipVariantId variant the guest flies
 * @param hostTeam           the host's team, always {@link #TEAM_A} after validation
 * @param guestTeam          the guest's team, always {@link #TEAM_B} after validation
 * @param timeLimitSeconds   at this elapsed time with both sides alive the arena ends in a draw
 */
public record CoopPvpSetup(String arenaId, String hostPlayerId, String guestPlayerId,
                           String hostShipVariantId, String guestShipVariantId,
                           int hostTeam, int guestTeam, long timeLimitSeconds) {

    /** Engine side 0 / first team. */
    public static final int TEAM_A = 0;
    /** Engine side 1 / second team. */
    public static final int TEAM_B = 1;
    /** "Somebody this arena does not name" - never a real team, never an engine side. */
    public static final int TEAM_UNKNOWN = -1;

    /** Five minutes: long enough for a real duel, short enough that a stalemate ends honestly. */
    public static final long DEFAULT_TIME_LIMIT_SECONDS = 300L;
    /** Below this an arena is a coin flip, so a smaller ask is raised rather than honoured. */
    public static final long MIN_TIME_LIMIT_SECONDS = 30L;
    /** An hour is already an absurd duel; a larger ask is a broken field, not a choice. */
    public static final long MAX_TIME_LIMIT_SECONDS = 3_600L;

    public CoopPvpSetup {
        arenaId = trim(arenaId);
        hostPlayerId = trim(hostPlayerId);
        guestPlayerId = trim(guestPlayerId);
        hostShipVariantId = trim(hostShipVariantId);
        guestShipVariantId = trim(guestShipVariantId);
        // Two players, two sides. Anything else is one of the two mistakes this arena exists to
        // avoid - a missing opponent, or both pilots hostile to themselves - so it is repaired here
        // rather than trusted all the way into an engine. A mirrored setup (guest first) is a valid
        // pair and must pass through unchanged.
        if (!isTeam(hostTeam) || !isTeam(guestTeam) || hostTeam == guestTeam) {
            hostTeam = TEAM_A;
            guestTeam = TEAM_B;
        }
        if (timeLimitSeconds <= 0L) {
            timeLimitSeconds = DEFAULT_TIME_LIMIT_SECONDS;
        } else {
            timeLimitSeconds = Math.max(MIN_TIME_LIMIT_SECONDS,
                    Math.min(MAX_TIME_LIMIT_SECONDS, timeLimitSeconds));
        }
    }

    /** The ordinary shape: host on team A, guest on team B, default time limit. */
    public static CoopPvpSetup create(String arenaId, String hostPlayerId, String guestPlayerId,
                                      String hostShipVariantId, String guestShipVariantId) {
        return new CoopPvpSetup(arenaId, hostPlayerId, guestPlayerId,
                hostShipVariantId, guestShipVariantId,
                TEAM_A, TEAM_B, DEFAULT_TIME_LIMIT_SECONDS);
    }

    /** True when this names two different players and the two teams are distinct. */
    public boolean isValid() {
        return !hostPlayerId.isEmpty() && !guestPlayerId.isEmpty()
                && !hostPlayerId.equals(guestPlayerId) && hostTeam != guestTeam
                && isTeam(hostTeam) && isTeam(guestTeam);
    }

    /** The team {@code playerId} fights on, or {@link #TEAM_UNKNOWN} for a stranger. */
    public int teamOf(String playerId) {
        String id = trim(playerId);
        if (id.isEmpty()) {
            return TEAM_UNKNOWN;
        }
        if (id.equals(hostPlayerId)) {
            return hostTeam;
        }
        if (id.equals(guestPlayerId)) {
            return guestTeam;
        }
        return TEAM_UNKNOWN;
    }

    /** The team a hull on engine side {@code owner} (0 or 1) belongs to. */
    public int teamOfOwner(int owner) {
        if (owner == 0) {
            return hostTeam;
        }
        if (owner == 1) {
            return guestTeam;
        }
        return TEAM_UNKNOWN;
    }

    /**
     * The engine side a hull on authority side {@code owner} must be built on for a client whose own
     * team is {@code localTeam}: side 0 is always "mine", side 1 always "theirs". On the authority
     * itself this is the identity, because the authority <em>is</em> side 0.
     */
    public int localSideFor(int owner, int localTeam) {
        int team = teamOfOwner(owner);
        if (team == TEAM_UNKNOWN || localTeam == TEAM_UNKNOWN) {
            return owner;
        }
        return team == localTeam ? 0 : 1;
    }

    /** The opponent of {@code team}, or {@link #TEAM_UNKNOWN}. */
    public int opponentOf(int team) {
        if (team == hostTeam) {
            return guestTeam;
        }
        if (team == guestTeam) {
            return hostTeam;
        }
        return TEAM_UNKNOWN;
    }

    /** The variant id the given team flies, or {@code ""} for a team this arena does not know. */
    public String variantOf(int team) {
        if (team == hostTeam) {
            return hostShipVariantId;
        }
        if (team == guestTeam) {
            return guestShipVariantId;
        }
        return "";
    }

    /**
     * The setup as the guest sees it inside {@code COMBAT_INIT}: same arena, same teams, but the two
     * players swapped so the client's own team can be read without knowing which id is "host".
     * Kept here (and not on the client) so the swap is testable without a session.
     */
    public CoopPvpSetup mirrored() {
        return new CoopPvpSetup(arenaId, guestPlayerId, hostPlayerId,
                guestShipVariantId, hostShipVariantId,
                guestTeam, hostTeam, timeLimitSeconds);
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    /** A real engine side: 0 or 1. */
    private static boolean isTeam(int team) {
        return team == TEAM_A || team == TEAM_B;
    }
}
