package coop.desync;

import com.fs.starfarer.api.campaign.CampaignClockAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.econ.Industry;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import coop.fleet.CoopLocations;
import coop.util.CoopLog;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * R4-2: reads the live campaign into the pure {@link CoopWorldFingerprint.WorldState}.
 *
 * <p>Everything engine-shaped lives here, and nowhere else in the desync package. The capture is
 * deliberately narrow: it touches the clock, the player-owned markets, the player faction's standing
 * table, and the NPC fleet list of the location the local player is in. It never reads credits,
 * cargo, the player's own fleet, or market stock - those differ between the two players by design and
 * would make the fingerprint useless.
 *
 * <p><b>Total.</b> Every read is wrapped per subsystem: a market that the engine refuses to describe,
 * a faction with no id, or a fleet that is half-disposed costs that one entry, not the sample. A
 * capture that cannot even find a sector or a clock returns {@code null}, and the pump then simply
 * does not send this interval rather than sending a fingerprint of an empty world.
 *
 * <p>Campaign thread only, once per {@link #CAPTURE_INTERVAL_MILLIS} per side.
 */
public final class CoopWorldSnapshot {

    /** How often a side samples and sends its world fingerprint. */
    public static final long CAPTURE_INTERVAL_MILLIS = 30_000L;

    /** The local fingerprint plus the location key it counted NPC fleets in. */
    public record Capture(CoopWorldFingerprint.Fingerprint fingerprint, String systemId) {
    }

    private CoopWorldSnapshot() {
    }

    /** Returns null when there is nothing to sample (no sector, no campaign clock). */
    public static Capture capture(SectorAPI sector) {
        if (sector == null) {
            return null;
        }
        try {
            CampaignClockAPI clock = sector.getClock();
            if (clock == null) {
                return null;
            }
            String timeKey = clock.getCycle() + "-" + clock.getMonth() + "-"
                    + clock.getDay() + "T" + clock.getHour();
            FactionAPI player = sector.getPlayerFaction();
            List<CoopWorldFingerprint.Colony> colonies = colonies(sector);
            List<CoopWorldFingerprint.Reputation> reputation = reputation(sector, player);
            CampaignFleetAPI playerFleet = sector.getPlayerFleet();
            LocationAPI location = playerFleet == null ? null : playerFleet.getContainingLocation();
            String systemId = CoopLocations.keyOf(location);
            List<CoopWorldFingerprint.NpcFleetCount> npc = npcFleets(location, playerFleet, player);
            CoopWorldFingerprint.WorldState state = new CoopWorldFingerprint.WorldState(
                    timeKey, colonies, reputation, npc);
            return new Capture(CoopWorldFingerprint.of(state), systemId);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.debug(CoopWorldSnapshot.class,
                    "Coop could not capture the world fingerprint: " + ex);
            return null;
        }
    }

    private static List<CoopWorldFingerprint.Colony> colonies(SectorAPI sector) {
        List<CoopWorldFingerprint.Colony> colonies = new ArrayList<>();
        try {
            if (sector.getEconomy() == null || sector.getEconomy().getMarketsCopy() == null) {
                return colonies;
            }
            for (MarketAPI market : sector.getEconomy().getMarketsCopy()) {
                if (market == null || !market.isPlayerOwned() || market.isPlanetConditionMarketOnly()) {
                    continue;
                }
                List<String> industries = new ArrayList<>();
                try {
                    if (market.getIndustries() != null) {
                        for (Industry industry : market.getIndustries()) {
                            if (industry != null && industry.getId() != null) {
                                industries.add(industry.getId());
                            }
                        }
                    }
                } catch (RuntimeException | LinkageError ex) {
                    // Keep the colony with whatever industries were readable: a colony missing from
                    // the fingerprint entirely would look like a divergence of its own.
                }
                colonies.add(new CoopWorldFingerprint.Colony(market.getName(), market.getSize(), industries));
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.debug(CoopWorldSnapshot.class,
                    "Coop could not enumerate player colonies for the world fingerprint: " + ex);
        }
        return colonies;
    }

    private static List<CoopWorldFingerprint.Reputation> reputation(SectorAPI sector, FactionAPI player) {
        List<CoopWorldFingerprint.Reputation> reputation = new ArrayList<>();
        if (player == null || player.getId() == null) {
            return reputation;
        }
        try {
            if (sector.getAllFactions() == null) {
                return reputation;
            }
            for (FactionAPI faction : sector.getAllFactions()) {
                if (faction == null || faction.getId() == null || faction.getId().equals(player.getId())) {
                    continue;
                }
                try {
                    reputation.add(new CoopWorldFingerprint.Reputation(faction.getId(),
                            CoopWorldFingerprint.roundReputation(player.getRelationship(faction.getId()))));
                } catch (RuntimeException | LinkageError ex) {
                    // One unreadable standing is skipped; the rest of the table still hashes.
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.debug(CoopWorldSnapshot.class,
                    "Coop could not enumerate faction standings for the world fingerprint: " + ex);
        }
        return reputation;
    }

    /**
     * Counts the NPC fleets of the local player's current location by faction. The local player's own
     * fleet, its mirrors and stations are excluded: the first two belong to the player faction (which
     * every observer has a different copy of), and stations are deterministic worldgen that says
     * nothing about replication.
     */
    private static List<CoopWorldFingerprint.NpcFleetCount> npcFleets(LocationAPI location,
                                                                      CampaignFleetAPI playerFleet,
                                                                      FactionAPI player) {
        List<CoopWorldFingerprint.NpcFleetCount> counts = new ArrayList<>();
        if (location == null) {
            return counts;
        }
        String playerFactionId = player == null ? null : player.getId();
        Map<String, Integer> byFaction = new TreeMap<>();
        try {
            if (location.getFleets() == null) {
                return counts;
            }
            for (CampaignFleetAPI fleet : location.getFleets()) {
                if (fleet == null || fleet == playerFleet) {
                    continue;
                }
                try {
                    if (fleet.isStationMode()) {
                        continue;
                    }
                    if (fleet.getFaction() == null || fleet.getFaction().getId() == null) {
                        continue;
                    }
                    String factionId = fleet.getFaction().getId();
                    if (factionId.isEmpty() || factionId.equals(playerFactionId)) {
                        continue;
                    }
                    byFaction.merge(factionId, 1, Integer::sum);
                } catch (RuntimeException | LinkageError ex) {
                    // A fleet that cannot describe itself is left out of this sample only.
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.debug(CoopWorldSnapshot.class,
                    "Coop could not enumerate NPC fleets for the world fingerprint: " + ex);
        }
        for (Map.Entry<String, Integer> entry : byFaction.entrySet()) {
            counts.add(new CoopWorldFingerprint.NpcFleetCount(entry.getKey(), entry.getValue()));
        }
        return counts;
    }
}
