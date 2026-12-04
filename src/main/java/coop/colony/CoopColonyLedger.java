package coop.colony;

import coop.campaign.CoopCreditTransfer;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * R10.2: an honest record of who paid for what, per colony.
 *
 * <p><b>Not a bank and not an escrow.</b> Money moves only when a player buys a queue entry, starts
 * an upgrade or founds the colony; that is the moment the engine has already debited the acting
 * player's own wallet. This class records the figure the engine charged ({@code QueueItem.cost()},
 * {@code Industry.getBuildCost()}, the colonisation cost the founding dialog charged) and never
 * moves a credit itself. The only transfer is the explicit "return half" action, which goes through
 * the existing {@link CoopCreditTransfer} — the ledger then records the refund so the same half
 * cannot be paid twice.
 *
 * <p><b>Why the figures are approximate by design.</b> A queue entry's {@code cost} is the amount
 * vanilla refunds on cancellation and stamps onto the industry, which makes it the best number
 * either client can read; discounts the player's skills applied at purchase are already inside it.
 * Vanilla does not expose the price of a <em>finished</em> industry, so a colony that existed before
 * this build starts its ledger at zero rather than at a guess.
 *
 * <p><b>Session scope.</b> The ledger is a session record, like every other ledger in the mod: it is
 * not saved, and a session start clears it. That is deliberate — the roadmap asks for "an honest
 * history of investments", and a number that survives a save would need a schema and a migration for
 * a figure both players can already read off their own wallet.
 */
public final class CoopColonyLedger {

    /** What a contribution paid for. */
    public enum Kind {
        FOUNDING,
        BUILD,
        UPGRADE,
        STATION,
        REFUND
    }

    /**
     * One contribution.
     *
     * @param key      dedup key; a re-delivered report must not add the same figure twice
     * @param credits  positive for money spent, negative for a refund paid back
     */
    public record Contribution(String key, String marketId, String playerId, String playerName,
                               long credits, Kind kind, long atMillis) {

        public Contribution {
            key = key == null ? "" : key.trim();
            marketId = marketId == null ? "" : marketId.trim();
            playerId = playerId == null ? "" : playerId.trim();
            playerName = playerName == null ? "" : playerName.trim();
            kind = kind == null ? OTHER_FALLBACK : kind;
        }

        public long refundableHalf() {
            return halfOf(Math.max(0L, credits));
        }
    }

    /** The kind a {@code null} is recorded as, rather than a nullable field. */
    private static final Kind OTHER_FALLBACK = Kind.BUILD;

    /** Two players' totals for one colony. */
    public record Totals(long local, long partner) {
        public long total() {
            return local + partner;
        }
    }

    private final List<Contribution> entries = new ArrayList<>();
    private final Set<String> keys = new LinkedHashSet<>();

    /**
     * Records one contribution.
     *
     * @return true when it was new; false when the key had already been recorded
     */
    public boolean record(String key, String marketId, String playerId, String playerName,
                          long credits, Kind kind, long atMillis) {
        if (key == null || key.trim().isEmpty()) {
            return false;
        }
        if (!keys.add(key.trim())) {
            return false;
        }
        entries.add(new Contribution(key, marketId, playerId, playerName, credits, kind, atMillis));
        return true;
    }

    /** Convenience without an explicit key: the fields themselves are the identity. */
    public boolean record(String marketId, String playerId, String playerName, long credits,
                          Kind kind, long atMillis) {
        String key = marketId + "|" + playerId + "|" + kind + "|" + credits + "|" + atMillis;
        return record(key, marketId, playerId, playerName, credits, kind, atMillis);
    }

    /** Everything recorded for one colony, oldest first. */
    public List<Contribution> entriesFor(String marketId) {
        List<Contribution> found = new ArrayList<>();
        for (Contribution entry : entries) {
            if (entry.marketId().equals(marketId)) {
                found.add(entry);
            }
        }
        return List.copyOf(found);
    }

    /** One player's net contribution to one colony (refunds subtract). */
    public long totalFor(String marketId, String playerId) {
        long total = 0L;
        for (Contribution entry : entries) {
            if (entry.marketId().equals(marketId) && entry.playerId().equals(playerId)) {
                total += entry.credits();
            }
        }
        return total;
    }

    /** Both players' totals for one colony. */
    public Totals totalsFor(String marketId, String localPlayerId, String partnerId) {
        return new Totals(totalFor(marketId, localPlayerId), totalFor(marketId, partnerId));
    }

    /**
     * How much the "return half" action would pay {@code beneficiaryId} for this colony: half of
     * what they put in, floored, never negative, clamped to what one credit grant can carry.
     *
     * @return 0 when there is nothing to return
     */
    public int halfRefundFor(String marketId, String beneficiaryId) {
        return clampGrant(halfOf(Math.max(0L, totalFor(marketId, beneficiaryId))));
    }

    /** Half of an amount, rounded down; negative input returns 0. */
    public static long halfOf(long amount) {
        return amount <= 0L ? 0L : amount / 2L;
    }

    /** The credit-transfer codec's own ceiling, so a refund can never be refused for size alone. */
    public static int clampGrant(long amount) {
        if (amount <= 0L) {
            return 0;
        }
        return (int) Math.min(amount, (long) CoopCreditTransfer.MAX_AMOUNT);
    }

    /** The part of a colony's ledger a UI row shows, in one short line. */
    public String summaryLine(String marketId, String localPlayerId, String partnerId,
                              String localName, String partnerName) {
        Totals totals = totalsFor(marketId, localPlayerId, partnerId);
        return (localName.isEmpty() ? "You" : localName) + " " + format(totals.local())
                + " / " + (partnerName.isEmpty() ? "partner" : partnerName)
                + " " + format(totals.partner());
    }

    /** Grouped, so a figure reads at a glance: {@code 12 500}. */
    public static String format(long credits) {
        String digits = Long.toString(Math.abs(credits));
        StringBuilder out = new StringBuilder(digits.length() + digits.length() / 3 + 1);
        if (credits < 0) {
            out.append('-');
        }
        for (int i = 0; i < digits.length(); i++) {
            if (i > 0 && (digits.length() - i) % 3 == 0) {
                out.append(' ');
            }
            out.append(digits.charAt(i));
        }
        return out.toString();
    }

    public int size() {
        return entries.size();
    }

    public void clear() {
        entries.clear();
        keys.clear();
    }

    /** Lower-case kind for a feed line. */
    public static String kindText(Kind kind) {
        return kind == null ? "build" : kind.name().toLowerCase(Locale.ROOT);
    }
}
