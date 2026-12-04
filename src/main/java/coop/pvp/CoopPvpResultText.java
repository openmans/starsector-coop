package coop.pvp;

/**
 * R5: the words on a PvP result screen, composed without an engine.
 *
 * <p>Both sides read the same {@link CoopPvpResult}, but each spells its own outcome from its own
 * team, and the reason line is the same sentence on both screens ("last ship destroyed", "time
 * limit", ...). Keeping the composition here makes the wording testable and keeps the combat
 * overlay a drawing surface.
 */
public final class CoopPvpResultText {

    private CoopPvpResultText() {
    }

    /** The big word: Victory / Defeat / Draw. */
    public static String headline(CoopPvpOutcome outcome, boolean russian) {
        CoopPvpOutcome value = outcome == null ? CoopPvpOutcome.DRAW : outcome;
        return russian ? value.russian() : value.english();
    }

    /**
     * The line under the headline: why the arena ended, in the player's language. An unknown reason
     * is shown verbatim rather than hidden - a wording bug must not also hide the ending.
     */
    public static String reasonLine(String reason, boolean russian) {
        String code = reason == null ? "" : reason.trim();
        return switch (code) {
            case "last_ship" -> russian
                    ? "У противника не осталось кораблей."
                    : "The other side has no ships left.";
            case "mutual_annihilation" -> russian
                    ? "Оба корабля уничтожены одновременно."
                    : "Both ships were destroyed at the same time.";
            case "time_limit" -> russian
                    ? "Время боя истекло - ничья."
                    : "The time limit ran out - a draw.";
            case "missing_side" -> russian
                    ? "Одна из сторон так и не вышла на арену - ничья."
                    : "One side never reached the arena - a draw.";
            case "no_ships" -> russian
                    ? "На арене не появилось ни одного корабля - ничья."
                    : "No ship ever appeared in the arena - a draw.";
            case "unfinished" -> russian
                    ? "Бой не был завершён."
                    : "The battle never finished.";
            default -> code.isEmpty() ? (russian ? "Бой окончен." : "The battle is over.")
                    : (russian ? "Причина: " + code + "." : "Reason: " + code + ".");
        };
    }

    /** The prompt that turns the result screen into the way back to the campaign. */
    public static String exitHint(boolean russian) {
        return russian
                ? "Enter или ЛКМ - вернуться в кампанию (без последствий)."
                : "Press Enter or click to return to the campaign (no consequences).";
    }

    /** The elided seconds line, e.g. {@code 2:07}. */
    public static String elapsed(long seconds, boolean russian) {
        long total = Math.max(0L, seconds);
        long minutes = total / 60L;
        long rest = total % 60L;
        String clock = minutes + ":" + (rest < 10 ? "0" : "") + rest;
        return russian ? "Длительность: " + clock : "Duration: " + clock;
    }
}
