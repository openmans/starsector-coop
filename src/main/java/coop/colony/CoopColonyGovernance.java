package coop.colony;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import coop.util.CoopLog;

/**
 * R10.1: who governs a colony, and therefore who may edit it.
 *
 * <p><b>Why this is not "ownership".</b> Both players share one faction, so
 * {@code market.isPlayerOwned()} is true on both engines for every colony. The question the wire
 * cannot answer is which <em>player</em> is responsible for a colony, and that is a social fact the
 * two clients have to agree on. This class stores it on the market
 * ({@code $coopGovernor} in market memory, as the roadmap specifies), so it rides the existing
 * absolute-state {@code COLONY_MGMT} channel with the rest of the colony instead of needing a
 * channel of its own.
 *
 * <p><b>Defaults.</b> The founder is the governor of a colony founded in this session;
 * {@link CoopColonySync} stamps {@code $coopFounder} and the governor together. A colony that
 * predates this feature has neither, and a governor of {@code ""} means "unassigned", which
 * {@link #canEdit} deliberately reads as <em>everybody may edit</em>: refusing edits on an
 * unassigned colony would freeze a working save the moment this build is installed. The host stamps
 * itself as governor on its first management report for such a market, which makes the assignment
 * deterministic and visible on both clients from then on.
 *
 * <p><b>Engine access is guarded.</b> Every market-memory call is wrapped: a market that throws or
 * has no memory must degrade to "unassigned", never take the net pump down.
 */
public final class CoopColonyGovernance {

    /** The assigned player id, stored on the market as the roadmap specifies. */
    public static final String MEMORY_GOVERNOR = "$coopGovernor";
    /** That player's display name, so the partner can render it before a session provides one. */
    public static final String MEMORY_GOVERNOR_NAME = "$coopGovernorName";
    /** True when the governor lets the other player edit this colony directly. */
    public static final String MEMORY_SHARED = "$coopGovernorShared";
    /** Who founded the colony, on the engine that saw the founding. */
    public static final String MEMORY_FOUNDER = "$coopFounder";
    /** System claims live in sector memory, keyed {@code $coopSystemClaim_<systemId>}. */
    public static final String SYSTEM_CLAIM_PREFIX = "$coopSystemClaim_";

    private CoopColonyGovernance() {
    }

    /**
     * The governor of one colony.
     *
     * @param playerId the assigned player, {@code ""} for an unassigned colony
     * @param name     that player's display name, {@code ""} when unknown
     * @param shared   true when the governor allows the partner to edit directly (the per-colony
     *                 half of {@code coop.colonyShared}; the option makes every colony shared)
     */
    public record Governor(String playerId, String name, boolean shared) {

        public static final Governor UNASSIGNED = new Governor("", "", false);

        public Governor {
            playerId = playerId == null ? "" : playerId.trim();
            name = name == null ? "" : name.trim();
            shared = shared && !playerId.isEmpty();
        }

        public boolean isAssigned() {
            return !playerId.isEmpty();
        }

        /** The name to render, with a neutral fallback. */
        public String displayName() {
            return name.isEmpty() ? (playerId.isEmpty() ? "" : playerId) : name;
        }

        /** True when {@code playerId} is the governor on record. */
        public boolean isGovernor(String otherPlayerId) {
            return isAssigned() && otherPlayerId != null && !otherPlayerId.trim().isEmpty()
                    && playerId.equals(otherPlayerId.trim());
        }

        /** True when this governor record already says everything {@code other} says. */
        public boolean sameAs(Governor other) {
            return other != null && playerId.equals(other.playerId)
                    && shared == other.shared;
        }
    }

    // ---- reading ---------------------------------------------------------------------------------

    /** The governor as stored on this engine, or {@link Governor#UNASSIGNED}. Never throws. */
    public static Governor read(MarketAPI market) {
        if (market == null) {
            return Governor.UNASSIGNED;
        }
        try {
            MemoryAPI memory = market.getMemoryWithoutUpdate();
            if (memory == null) {
                return Governor.UNASSIGNED;
            }
            Object raw = memory.get(MEMORY_GOVERNOR);
            if (!(raw instanceof String id) || id.isBlank()) {
                return Governor.UNASSIGNED;
            }
            Object rawName = memory.get(MEMORY_GOVERNOR_NAME);
            String name = rawName instanceof String text ? text : "";
            boolean shared = Boolean.TRUE.equals(memory.get(MEMORY_SHARED));
            return new Governor(id, name, shared);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopColonyGovernance.class,
                    "Could not read the coop governor of " + safeMarketId(market), ex);
            return Governor.UNASSIGNED;
        }
    }

    /**
     * Writes the governor to the market. A write that fails is reported, not thrown: the next
     * absolute management report carries the same record again.
     *
     * @return true when the market now holds this governor
     */
    public static boolean write(MarketAPI market, Governor governor) {
        if (market == null || governor == null) {
            return false;
        }
        try {
            MemoryAPI memory = market.getMemoryWithoutUpdate();
            if (memory == null) {
                return false;
            }
            if (!governor.isAssigned()) {
                memory.unset(MEMORY_GOVERNOR);
                memory.unset(MEMORY_GOVERNOR_NAME);
                memory.unset(MEMORY_SHARED);
                return true;
            }
            memory.set(MEMORY_GOVERNOR, governor.playerId());
            if (governor.name().isEmpty()) {
                memory.unset(MEMORY_GOVERNOR_NAME);
            } else {
                memory.set(MEMORY_GOVERNOR_NAME, governor.name());
            }
            if (governor.shared()) {
                memory.set(MEMORY_SHARED, Boolean.TRUE);
            } else {
                memory.unset(MEMORY_SHARED);
            }
            return true;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopColonyGovernance.class,
                    "Could not write the coop governor of " + safeMarketId(market), ex);
            return false;
        }
    }

    /** Remembers who founded a market, so the default governor survives a record rewrite. */
    public static void noteFounder(MarketAPI market, String founderId) {
        if (market == null || founderId == null || founderId.trim().isEmpty()) {
            return;
        }
        try {
            MemoryAPI memory = market.getMemoryWithoutUpdate();
            if (memory != null) {
                memory.set(MEMORY_FOUNDER, founderId.trim());
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopColonyGovernance.class,
                    "Could not record the founder of " + safeMarketId(market), ex);
        }
    }

    /** The founder recorded on this engine, or {@code ""}. */
    public static String founderOf(MarketAPI market) {
        if (market == null) {
            return "";
        }
        try {
            MemoryAPI memory = market.getMemoryWithoutUpdate();
            Object raw = memory == null ? null : memory.get(MEMORY_FOUNDER);
            return raw instanceof String id ? id : "";
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /**
     * The governor this colony should carry, resolved from what this engine knows.
     *
     * @param stored     the market's own record
     * @param founderId  the founder recorded here, {@code ""} when unknown
     * @param localId    this client's player id, used when nothing else names a governor
     * @param localName  this client's display name
     * @param hostSide   true on the host, which is the side allowed to stamp a default
     */
    public static Governor resolve(Governor stored, String founderId, String localId,
                                   String localName, boolean hostSide) {
        if (stored != null && stored.isAssigned()) {
            return stored.name().isEmpty() && stored.isGovernor(localId)
                    ? new Governor(stored.playerId(), localName, stored.shared()) : stored;
        }
        if (founderId != null && !founderId.trim().isEmpty()) {
            return new Governor(founderId, founderId.equals(localId) ? localName : "", false);
        }
        // An old colony has no founder on record. Only the host stamps a default, so the two
        // clients cannot race two different answers at each other; a guest's unassigned record is
        // simply "everybody may edit" until the host's next report arrives.
        if (hostSide && localId != null && !localId.trim().isEmpty()) {
            return new Governor(localId, localName, false);
        }
        return Governor.UNASSIGNED;
    }

    // ---- permission ------------------------------------------------------------------------------

    /**
     * Whether {@code playerId} may edit the colony directly.
     *
     * <p>Unassigned means yes (see the class doc). Otherwise the governor, or anybody while the
     * colony is shared. {@code sharedEverywhere} is the {@code coop.colonyShared} policy: a host who
     * turns it on hands every colony to both players in one gesture, which is the documented
     * escape hatch from governance.
     */
    public static boolean canEdit(Governor governor, String playerId, boolean sharedEverywhere) {
        if (governor == null || !governor.isAssigned()) {
            return true;
        }
        return sharedEverywhere || governor.shared() || governor.isGovernor(playerId);
    }

    /** Whether the governor record the peer sent may replace the local one. */
    public static boolean acceptsGovernorChange(Governor local, Governor reported, String reporterId,
                                                String localPlayerId) {
        if (reported == null || local == null) {
            return true;
        }
        if (!local.isAssigned()) {
            return true;
        }
        if (local.sameAs(reported)) {
            return true;
        }
        // The governor may hand the colony over or change the sharing flag; nobody else may move
        // the seat, and that includes a report that names the local player.
        return local.isGovernor(reporterId);
    }

    // ---- system claims (R10.7) -------------------------------------------------------------------

    /** The sector-memory key a system claim lives under. */
    public static String systemClaimKey(String systemId) {
        return SYSTEM_CLAIM_PREFIX + (systemId == null ? "" : systemId.trim());
    }

    /** The player a system is claimed by, or {@code ""} when it is unclaimed. */
    public static String readSystemClaim(String systemId) {
        if (systemId == null || systemId.trim().isEmpty()) {
            return "";
        }
        try {
            SectorAPI sector = Global.getSector();
            MemoryAPI memory = sector == null ? null : sector.getMemoryWithoutUpdate();
            Object raw = memory == null ? null : memory.get(systemClaimKey(systemId));
            return raw instanceof String id ? id : "";
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopColonyGovernance.class,
                    "Could not read the coop claim on system " + systemId, ex);
            return "";
        }
    }

    /** Sets (or with a blank player clears) a system claim. */
    public static boolean writeSystemClaim(String systemId, String playerId) {
        if (systemId == null || systemId.trim().isEmpty()) {
            return false;
        }
        try {
            SectorAPI sector = Global.getSector();
            MemoryAPI memory = sector == null ? null : sector.getMemoryWithoutUpdate();
            if (memory == null) {
                return false;
            }
            if (playerId == null || playerId.trim().isEmpty()) {
                memory.unset(systemClaimKey(systemId));
            } else {
                memory.set(systemClaimKey(systemId), playerId.trim());
            }
            return true;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopColonyGovernance.class,
                    "Could not write the coop claim on system " + systemId, ex);
            return false;
        }
    }

    private static String safeMarketId(MarketAPI market) {
        try {
            return market.getId() == null ? "?" : market.getId();
        } catch (RuntimeException | LinkageError ex) {
            return "?";
        }
    }
}
