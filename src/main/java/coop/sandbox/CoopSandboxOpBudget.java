package coop.sandbox;

/**
 * R11.2: how many ordnance points a fit spends out of what the hull has.
 *
 * <p>Vanilla computes both numbers from the live variant and the player's skills, so the dialog
 * cannot add them up itself: {@code computeOPCost} counts weapons, hullmods, vents and capacitors
 * with the same modifiers the refit screen uses. This value therefore carries the two totals and
 * nothing else; {@link #over()} is the one rule the dialog needs - a fit that spends more than the
 * hull has cannot be applied or saved.
 *
 * <p>{@link #unknown()} means "the engine could not tell" (no campaign, no stats): the dialog then
 * shows a dash and does not block, because refusing every fit on a missing number would be worse
 * than letting the engine be the judge when the hull is built.
 */
public record CoopSandboxOpBudget(int used, int available, boolean known) {

    public CoopSandboxOpBudget {
        used = Math.max(0, used);
        available = Math.max(0, available);
    }

    /** A budget the caller could not compute; never blocks. */
    public static CoopSandboxOpBudget unknown() {
        return new CoopSandboxOpBudget(0, 0, false);
    }

    /** A known budget, with availability clamped at zero. */
    public static CoopSandboxOpBudget of(int used, int available) {
        return new CoopSandboxOpBudget(used, available, true);
    }

    /** Points left; negative when the fit overspends. */
    public int free() {
        return available - used;
    }

    /** True when a known budget is overspent. An unknown budget never blocks. */
    public boolean over() {
        return known && used > available;
    }

    /** How many points the fit is over, or 0. */
    public int overBy() {
        return over() ? used - available : 0;
    }

    /** {@code OP 42/60}, {@code OP 72/60 (over by 12)}, or {@code OP -/-} when unknown. */
    public String label() {
        if (!known) {
            return "OP -/-";
        }
        return "OP " + used + "/" + available + (over() ? " (over by " + overBy() + ")" : "");
    }
}
