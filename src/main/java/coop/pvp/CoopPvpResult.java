package coop.pvp;

/**
 * R5: what one side of a PvP arena is told when it is over.
 *
 * <p>The authority decides the ending ({@link CoopPvpMatch}), turns it into this record once, and
 * ships it to the guest as {@code EVT_PVP_RESULT}. Both sides then read the same record: the winner
 * is a <em>team</em>, and each side asks {@link #outcomeFor(int)} with its own team, so one record
 * produces "victory" on one screen and "defeat" on the other without either side trusting the other
 * to phrase it.
 *
 * <p>{@code winnerTeam} is {@link #DRAW} for a draw; {@code reason} is the machine-readable ending
 * ({@code last_ship}, {@code time_limit}, {@code mutual_annihilation}, {@code missing_side},
 * {@code no_ships}) so the screen and the log agree without parsing prose.
 */
public record CoopPvpResult(int winnerTeam, String reason, long elapsedSeconds) {

    /** No winner: the arena ran out of time, or both sides were gone at once. */
    public static final int DRAW = -1;

    public CoopPvpResult {
        reason = reason == null ? "" : reason.trim();
        elapsedSeconds = Math.max(0L, elapsedSeconds);
    }

    /** The result from a finished match; an unfinished match is a programming error, not a draw. */
    public static CoopPvpResult of(CoopPvpMatch match, CoopPvpSetup setup, long nowMillis) {
        if (match == null || !match.finished()) {
            return draw("unfinished", 0L);
        }
        int hostTeam = setup == null ? CoopPvpSetup.TEAM_A : setup.hostTeam();
        int guestTeam = setup == null ? CoopPvpSetup.TEAM_B : setup.guestTeam();
        int winner;
        if (match.outcome() == CoopPvpMatch.Outcome.HOST_WIN) {
            winner = hostTeam;
        } else if (match.outcome() == CoopPvpMatch.Outcome.GUEST_WIN) {
            winner = guestTeam;
        } else {
            winner = DRAW;
        }
        return new CoopPvpResult(winner, reasonName(match.reason()), match.elapsedSeconds(nowMillis));
    }

    public static CoopPvpResult draw(String reason, long elapsedSeconds) {
        return new CoopPvpResult(DRAW, reason, elapsedSeconds);
    }

    /** Whether this is a draw (no winner). */
    public boolean isDraw() {
        return winnerTeam != CoopPvpSetup.TEAM_A && winnerTeam != CoopPvpSetup.TEAM_B;
    }

    /** How the arena reads to a player on {@code localTeam}. */
    public CoopPvpOutcome outcomeFor(int localTeam) {
        if (isDraw() || localTeam == CoopPvpSetup.TEAM_UNKNOWN) {
            return CoopPvpOutcome.DRAW;
        }
        return winnerTeam == localTeam ? CoopPvpOutcome.VICTORY : CoopPvpOutcome.DEFEAT;
    }

    /** One line for the log: {@code winner=0 reason=last_ship 42s}. */
    public String describe() {
        return "winner=" + (isDraw() ? "draw" : String.valueOf(winnerTeam))
                + " reason=" + reason + " " + elapsedSeconds + "s";
    }

    /** Wire name of a match reason; unknown reasons keep their name rather than becoming """. */
    public static String reasonName(CoopPvpMatch.Reason reason) {
        if (reason == null) {
            return "";
        }
        return switch (reason) {
            case NONE -> "";
            case LAST_SHIP -> "last_ship";
            case MUTUAL_ANNIHILATION -> "mutual_annihilation";
            case TIME_LIMIT -> "time_limit";
            case MISSING_SIDE -> "missing_side";
            case NO_SHIPS -> "no_ships";
        };
    }
}
