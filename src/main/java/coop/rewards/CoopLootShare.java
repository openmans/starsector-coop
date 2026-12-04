package coop.rewards;

import java.util.Objects;

/**
 * R9.4: the post-battle loot split, as pure arithmetic.
 *
 * <p>{@link CoopRewardSplitter#splitSalvageCredits(long, int, String)} already answers "how much of a
 * loot value does the partner get under {@code coop.lootSplit}" - that is the rule the recovered-wreck
 * dialog has used since Item 2.4. What was missing was a loot value for the <em>ordinary</em>
 * aftermath of a battle: the salvage sitting in the enemy hulls the battle destroyed, which the
 * fighting player is the one who can pick up.
 *
 * <p>The engine gives the mod no event for "the player took an item off a debris field", so the value
 * is measured where it is created: the engaged fleets' rosters are read when the battle begins and
 * diffed when it ends, and every member that did not come back is priced at its hull's
 * {@code getBaseValue()} - the same pricing the wreck-recovery path already uses. This class owns the
 * two pure steps over that: summing the destroyed values without overflowing, and splitting the total
 * under the policy. No engine, no I/O, no clock - see {@code CoopLootShareTest}.
 *
 * <p><b>Why the rule is not re-derived here.</b> Rounding is the one thing two engines splitting the
 * same total must agree on, and {@link CoopRewardSplitter} already pins it: the local share truncates
 * and the remainder goes to the partner, so {@code fightingShare + partnerShare == lootValue} for
 * every value. Wrapping it instead of copying it means a change to the rounding rule reaches both the
 * wreck dialog and this settlement at once.
 */
public final class CoopLootShare {

    private CoopLootShare() {
    }

    /** One divided loot total. {@code fightingShare + partnerShare == total} always holds. */
    public record Share(long fightingShare, long partnerShare) {

        public long total() {
            return fightingShare + partnerShare;
        }

        public boolean isZero() {
            return fightingShare == 0L && partnerShare == 0L;
        }
    }

    /**
     * Splits the credit value of ordinary battle loot: the fighting player keeps their share, the
     * partner is owed the rest under {@code coop.lootSplit=equal}, and under {@code pilot-keeps} the
     * fighting player keeps everything.
     *
     * @param lootValue    the summed base value of the enemy hulls the battle destroyed, in credits
     * @param participants how many players the session has (2 when unknown)
     * @param policy       {@code coop.lootSplit}: {@code equal} or {@code pilot-keeps}
     */
    public static Share split(long lootValue, int participants, String policy) {
        long value = Math.max(0L, lootValue);
        // The splitter already answers "one player, or nobody": participants <= 1 keeps everything,
        // which is what a solo battle is. Passing the count straight through keeps that rule in one
        // place instead of re-deriving it here.
        CoopRewardSplitter.Split split = CoopRewardSplitter.splitSalvageCredits(value,
                participants, policy);
        return new Share(split.localShare(), split.remoteShare());
    }

    /** True when the configured policy shares loot at all. Blank reads as the {@code equal} default. */
    public static boolean shares(String policy) {
        String trimmed = policy == null ? "" : policy.trim();
        return trimmed.isEmpty() || "equal".equalsIgnoreCase(trimmed);
    }

    /**
     * Sums hull base values into a loot total, saturating at {@link Long#MAX_VALUE} rather than
     * wrapping negative. A hull whose value the engine would not give reads as {@code 0}: a loot
     * settlement must never invent credits for a hull it could not price.
     */
    public static long totalValue(Iterable<Long> hullValues) {
        long total = 0L;
        if (hullValues == null) {
            return total;
        }
        for (Long value : hullValues) {
            total = addValue(total, value == null ? 0L : value);
        }
        return total;
    }

    /** One saturating addition: {@code Long.MAX_VALUE} is the ceiling, never a wrapped negative. */
    public static long addValue(long running, long value) {
        if (value <= 0L) {
            return Math.max(0L, running);
        }
        long base = Math.max(0L, running);
        return base > Long.MAX_VALUE - value ? Long.MAX_VALUE : base + value;
    }

    /** Clamps a streamed credit amount into what a {@code CREDITS_GRANT} can carry. */
    public static int grantAmount(long partnerShare, int maxAmount) {
        if (partnerShare <= 0L || maxAmount <= 0) {
            return 0;
        }
        return (int) Math.min(partnerShare, maxAmount);
    }

    /** A policy string, trimmed and never null: what the log lines print. */
    public static String policyName(String policy) {
        String trimmed = Objects.toString(policy, "").trim();
        return trimmed.isEmpty() ? "equal" : trimmed;
    }
}
