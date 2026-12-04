package coop.colony;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.econ.Industry;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.econ.impl.ConstructionQueue;
import com.fs.starfarer.api.loading.IndustrySpecAPI;
import coop.ui.CoopUiLang;
import coop.util.CoopLog;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * R10.4: the "Colonies" section of the Coop Session page — one row per player colony.
 *
 * <p><b>Everything here is a read.</b> The row is built on the frame it is drawn from the live market
 * and the live session (who is where), with no traffic of its own: the income, the queue and the
 * defence state are already replicated by the colony channels, and the players' locations are already
 * known from the fleet snapshot. A page that asked the partner for its own numbers would be a second
 * source of truth for figures that must agree.
 *
 * <p><b>Build time comes from the spec.</b> A queue entry is not an industry yet, so the only
 * remaining-days figure the API offers is the spec's own build time; an industry already under
 * construction reports the vanilla progress text. The row says which one it is showing rather than
 * pretending a queue entry has a precise finish date.
 *
 * <p><b>Defence is what the colony has, not a prediction.</b> Ground defences, heavy batteries and a
 * station are listed by presence, plus stability — the three things a player actually flies out to
 * check before an expedition lands.
 */
public final class CoopColonyBoard {

    private CoopColonyBoard() {
    }

    /**
     * One colony row.
     *
     * @param ledgerLocal   this player's recorded contribution to this colony
     * @param ledgerPartner the partner's recorded contribution
     * @param votePending   the destructive action waiting for this player's answer, or {@code ""}
     */
    public record Row(String marketId, String name, String systemName, String governor,
                      boolean localGovernor, boolean shared, long incomePerMonth,
                      String queueText, String defenceText, String playersHere,
                      String claimOwner, boolean localClaim, String votePending, long ledgerLocal,
                      long ledgerPartner, String editRequest, String defenceClaim,
                      String systemId) {

        public Row {
            marketId = marketId == null ? "" : marketId;
            name = name == null || name.isBlank() ? marketId : name;
            systemName = systemName == null ? "" : systemName;
            governor = governor == null ? "" : governor;
            queueText = queueText == null ? "" : queueText;
            defenceText = defenceText == null ? "" : defenceText;
            playersHere = playersHere == null ? "" : playersHere;
            claimOwner = claimOwner == null ? "" : claimOwner;
            votePending = votePending == null ? "" : votePending;
            editRequest = editRequest == null ? "" : editRequest;
            defenceClaim = defenceClaim == null ? "" : defenceClaim;
            systemId = systemId == null ? "" : systemId;
        }

        public boolean hasQueue() {
            return !queueText.isEmpty();
        }

        public boolean hasVote() {
            return !votePending.isEmpty();
        }

        public boolean hasGovernor() {
            return !governor.isEmpty();
        }

        public boolean hasEditRequest() {
            return !editRequest.isEmpty();
        }

        public boolean hasDefenceClaim() {
            return !defenceClaim.isEmpty();
        }

        /** A copy carrying the session-side notes the page shows next to the colony's own state. */
        public Row withSessionNotes(String newEditRequest, String newDefenceClaim) {
            return new Row(marketId, name, systemName, governor, localGovernor, shared,
                    incomePerMonth, queueText, defenceText, playersHere, claimOwner, localClaim,
                    votePending, ledgerLocal, ledgerPartner, newEditRequest, newDefenceClaim,
                    systemId);
        }
    }

    /**
     * Builds every row, in market order.
     *
     * @param localPlayerId    this client's id
     * @param localName        this client's display name
     * @param partnerId        the other player's id, {@code ""} in solo
     * @param partnerName      the other player's display name
     * @param localSystemName  the system this client's fleet is in, {@code ""} when unknown
     * @param partnerSystemName the system the partner's mirror is in, {@code ""} when unknown
     * @param sharedEverywhere the {@code coop.colonyShared} policy
     * @param ledger           the contributions ledger (may be empty)
     * @param pendingVote      the proposal waiting for an answer, or {@code null}
     */
    public static List<Row> rows(String localPlayerId, String localName, String partnerId,
                                 String partnerName, String localSystemName,
                                 String partnerSystemName, boolean sharedEverywhere,
                                 CoopColonyLedger ledger,
                                 CoopColonyVote.Proposal pendingVote) {
        List<Row> rows = new ArrayList<>();
        for (MarketAPI market : colonies()) {
            Row row = row(market, localPlayerId, localName, partnerId, partnerName,
                    localSystemName, partnerSystemName, sharedEverywhere, ledger, pendingVote);
            if (row != null) {
                rows.add(row);
            }
        }
        return rows;
    }

    /** One market's row, or {@code null} when it cannot be read. */
    public static Row row(MarketAPI market, String localPlayerId, String localName,
                          String partnerId, String partnerName, String localSystemName,
                          String partnerSystemName, boolean sharedEverywhere,
                          CoopColonyLedger ledger, CoopColonyVote.Proposal pendingVote) {
        if (market == null) {
            return null;
        }
        try {
            CoopColonyGovernance.Governor governor = CoopColonyGovernance.read(market);
            String systemId = systemId(market);
            String systemName = systemName(market);
            String claimRaw = CoopColonyGovernance.readSystemClaim(systemId);
            String claimOwner = ownerName(claimRaw, localPlayerId, localName, partnerId, partnerName);
            long local = ledger == null ? 0L : ledger.totalFor(market.getId(), localPlayerId);
            long partner = ledger == null ? 0L : ledger.totalFor(market.getId(), partnerId);
            String vote = pendingVote != null && market.getId().equals(pendingVote.marketId())
                    ? pendingVote.subject() : "";
            return new Row(market.getId(), market.getName(), systemName,
                    governor.isAssigned() ? governor.displayName() : "",
                    governor.isGovernor(localPlayerId),
                    sharedEverywhere || governor.shared(),
                    Math.round(market.getNetIncome()),
                    queueText(market), defenceText(market),
                    playersHere(localSystemName, partnerSystemName, systemName),
                    claimOwner, !claimRaw.isEmpty() && claimRaw.equals(localPlayerId), vote, local,
                    partner, "", "", systemId);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopColonyBoard.class,
                    "Could not build the coop colony row for " + safeId(market), ex);
            return null;
        }
    }

    /** Every player colony in the economy, hyperspace excluded. */
    public static List<MarketAPI> colonies() {
        List<MarketAPI> colonies = new ArrayList<>();
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null || sector.getEconomy() == null) {
                return colonies;
            }
            for (MarketAPI market : sector.getEconomy().getMarketsCopy()) {
                if (market == null || !market.isInEconomy() || !market.isPlayerOwned()
                        || market.isPlanetConditionMarketOnly()) {
                    continue;
                }
                LocationAPI location = market.getContainingLocation();
                if (location == null || location.isHyperspace()) {
                    continue;
                }
                colonies.add(market);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopColonyBoard.class, "Could not list the coop colonies", ex);
        }
        return colonies;
    }

    // ---- row pieces ------------------------------------------------------------------------------

    /**
     * The construction queue and what is left of it.
     *
     * <p>An industry already building reports vanilla's own progress text; a queue entry that has not
     * started cannot know a start date, so it shows its spec build time. Both are prefixed with the
     * industry id so the row is actionable ("what do I cancel").
     */
    public static String queueText(MarketAPI market) {
        if (market == null) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        try {
            ConstructionQueue queue = market.getConstructionQueue();
            if (queue != null && queue.getItems() != null) {
                for (ConstructionQueue.ConstructionQueueItem item : queue.getItems()) {
                    if (item == null || item.id == null || item.id.isBlank()) {
                        continue;
                    }
                    parts.add(item.id + " " + buildDaysText(item.id));
                }
            }
            for (Industry industry : market.getIndustries()) {
                if (industry == null || industry.getId() == null) {
                    continue;
                }
                if (industry.isBuilding() || industry.isUpgrading()) {
                    String progress = safeProgressText(industry);
                    if (!progress.isEmpty()) {
                        parts.add(industry.getId() + " " + progress);
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopColonyBoard.class,
                    "Could not read the coop colony queue of " + safeId(market), ex);
        }
        return String.join(", ", parts);
    }

    /** {@code 60 d} for a spec's build time, or {@code ? d} when the spec cannot be read. */
    public static String buildDaysText(String industryId) {
        try {
            IndustrySpecAPI spec = Global.getSettings() == null ? null
                    : Global.getSettings().getIndustrySpec(industryId);
            if (spec == null) {
                return "? d";
            }
            return Math.round(spec.getBuildTime()) + " d";
        } catch (RuntimeException | LinkageError ex) {
            return "? d";
        }
    }

    /** Ground defences, batteries, a station, then stability. */
    public static String defenceText(MarketAPI market) {
        if (market == null) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        try {
            for (Industry industry : market.getIndustries()) {
                if (industry == null || industry.getId() == null) {
                    continue;
                }
                String id = industry.getId().toLowerCase(Locale.ROOT);
                if (id.startsWith("grounddefenses") || id.startsWith("heavybatteries")
                        || CoopColonyDiff.isStation(id)) {
                    parts.add(industry.getCurrentName() == null ? id : industry.getCurrentName());
                }
            }
            parts.add(CoopUiLang.tr("stability ", "стабильность ") + Math.round(market.getStabilityValue()));
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopColonyBoard.class,
                    "Could not read the coop colony defence of " + safeId(market), ex);
        }
        return String.join(", ", parts);
    }

    /** Who of the two players stands in the colony's system. */
    public static String playersHere(String localSystemName, String partnerSystemName,
                                     String colonySystemName) {
        List<String> players = new ArrayList<>();
        String colony = colonySystemName == null ? "" : colonySystemName;
        if (!colony.isEmpty() && colony.equals(localSystemName)) {
            players.add(CoopUiLang.tr("you", "вы"));
        }
        if (!colony.isEmpty() && colony.equals(partnerSystemName)) {
            players.add(CoopUiLang.tr("partner", "напарник"));
        }
        return String.join(", ", players);
    }

    /** The display name of a player id, {@code ""} for an unclaimed system. */
    public static String ownerName(String playerId, String localPlayerId, String localName,
                                   String partnerId, String partnerName) {
        if (playerId == null || playerId.isEmpty()) {
            return "";
        }
        if (playerId.equals(localPlayerId)) {
            return localName == null || localName.isEmpty()
                    ? CoopUiLang.tr("you", "вы") : localName;
        }
        if (playerId.equals(partnerId)) {
            return partnerName == null || partnerName.isEmpty()
                    ? CoopUiLang.tr("partner", "напарник") : partnerName;
        }
        return playerId;
    }

    /** The income figure with its sign and grouping, for the page. */
    public static String incomeText(long incomePerMonth) {
        return CoopColonyLedger.format(incomePerMonth) + " / mo";
    }

    // ---- engine helpers --------------------------------------------------------------------------

    static String systemId(MarketAPI market) {
        StarSystemAPI system = market == null ? null : market.getStarSystem();
        return system == null || system.getId() == null ? "" : system.getId();
    }

    static String systemName(MarketAPI market) {
        StarSystemAPI system = market == null ? null : market.getStarSystem();
        return system == null || system.getName() == null ? "" : system.getName();
    }

    private static String safeProgressText(Industry industry) {
        try {
            String text = industry.getBuildOrUpgradeProgressText();
            return text == null ? "" : text.trim();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private static String safeId(MarketAPI market) {
        try {
            return market.getId() == null ? "?" : market.getId();
        } catch (RuntimeException | LinkageError ex) {
            return "?";
        }
    }
}
