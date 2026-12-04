package coop.pvp;

/**
 * How one side's screen reads after {@link CoopPvpResult#outcomeFor(int)}.
 *
 * <p>Three words, deliberately: a PvP arena has a winner or it does not, and "поражение" is not a
 * different state from "победа" the other player got.
 */
public enum CoopPvpOutcome {
    VICTORY("Victory", "Победа"),
    DEFEAT("Defeat", "Поражение"),
    DRAW("Draw", "Ничья");

    private final String english;
    private final String russian;

    CoopPvpOutcome(String english, String russian) {
        this.english = english;
        this.russian = russian;
    }

    public String english() {
        return english;
    }

    public String russian() {
        return russian;
    }
}
