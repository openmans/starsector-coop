package coop.campaign;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.comm.IntelManagerAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.intel.FactionCommissionIntel;
import com.fs.starfarer.api.util.Misc;
import coop.combat.CoopBattleResult;
import coop.fleet.CoopFleetSnapshot;
import coop.fleet.CoopLocations;
import coop.handshake.CoopChecksum;
import coop.net.CoopMessages;
import coop.util.CoopLog;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Host-side commission payouts for the whole crew.
 *
 * <p>{@link CoopCommissionSync} mirrors only the {@code $fcm_faction} flag, because a second
 * {@code FactionCommissionIntel} on the guest would run a second salary, a second bounty ledger and
 * a second set of reputation changes. That leaves two reward streams with no path to the guest:
 * the monthly stipend vanilla pays the host, and the per-kill commission bounty vanilla pays the
 * host when the host fights. This class closes both without giving the guest an intel object:
 *
 * <ul>
 *   <li><b>Monthly stipend.</b> At every campaign month end the host computes the stipend its live
 *       commission would pay ({@link FactionCommissionIntel#computeStipend()}, public in the API)
 *       and sends it to the guest through the ordinary {@code CREDITS_GRANT} ledger. The host's
 *       own copy is already paid by {@code CoreScript}; this is the guest's copy, not a split, so
 *       neither wallet can end up short when a grant is delayed or the session ends.</li>
 *   <li><b>Commission bounty.</b> Vanilla pays the host for hostile hulls the <em>host</em> kills
 *       ({@code FactionCommissionIntel.reportBattleOccurred}). A guest battle never reaches that
 *       method, so the host computes what the commission would have paid for the guest's kills,
 *       before {@code CoopBattleResultReconciler} despawns the fleets, and grants that amount to
 *       the guest. Host battles keep their vanilla payout; combat rewards stay pilot-keeps, the
 *       same rule the battle-result record documents for XP, salvage and recoveries.</li>
 * </ul>
 *
 * <p><b>Deduplication.</b> Both grants are at-most-once per event: a stipend per settled report
 * timestamp, a bounty per battle id. The ledger ids are deterministic ({@code sessionId} plus the
 * month timestamp, or a SHA-256 of the battle id), so even a retry after a transport exception
 * resolves to the same id and the receiver's own {@code CREDITS_GRANT} ledger pays it once.
 *
 * <p><b>Why MethodHandles for one float.</b> {@code baseBounty} is {@code protected} on
 * {@code FactionCommissionIntel}; it is the per-hull-size rate vanilla uses. Reading it exactly is
 * worth one sandbox-safe getter, because a mod that changes {@code factionCommissionBounty} should
 * not silently disagree with the amount the host's own battles pay. If the lookup ever fails the
 * constructor's own settings formula is used as a fallback.
 */
public final class CoopCommissionRewardSync {

    /** The host's live commission, as the two reward paths need it. */
    public record Commission(String factionId, int monthlyStipend, float baseBounty) {
        public Commission {
            factionId = factionId == null ? "" : factionId;
        }
    }

    /** Engine seam so the arithmetic and the dedup are testable without a sector. */
    public interface World {
        /** The active host commission, or {@code null} when there is none. */
        Commission captureCommission();

        /**
         * Hull sizes of hostile ships the guest destroyed or lost in this battle, read from the
         * host's still-live fleets. Called before the battle reconciler despawns anything.
         */
        List<ShipAPI.HullSize> hostileLosses(Commission commission, CoopBattleResult result);
    }

    /** Sends one reliable {@code CREDITS_GRANT}; the replicator supplies the real transport. */
    public interface Sender {
        void send(String ledgerId, int amount, String reason);
    }

    private static final int MAX_REMEMBERED_EVENTS = 512;

    private final World world;
    private final Sender sender;
    private final Set<Long> paidMonths = new LinkedHashSet<>();
    private final Set<String> paidBattles = new LinkedHashSet<>();

    public CoopCommissionRewardSync(World world, Sender sender) {
        this.world = Objects.requireNonNull(world, "world");
        this.sender = Objects.requireNonNull(sender, "sender");
    }

    /**
     * Host month end: grant the guest the stipend the live commission pays.
     *
     * @param monthTimestamp the settled monthly report's timestamp, or {@code <= 0} when the caller
     *                       has none. A report timestamp is the dedup key: the tutorial can re-fire
     *                       the callback for a month that was already paid, and two grants must not
     *                       leave one wallet.
     */
    public void onMonthEnd(String sessionId, long monthTimestamp) {
        if (sessionId == null || sessionId.isBlank() || monthTimestamp <= 0L) {
            return;
        }
        if (paidMonths.contains(monthTimestamp)) {
            return;
        }
        Commission commission = captureCommission();
        if (commission == null || commission.monthlyStipend() <= 0) {
            return;
        }
        int amount = Math.min(commission.monthlyStipend(), CoopMessages.MAX_CREDITS_GRANT);
        String ledgerId = sessionId + "-commission-salary-" + monthTimestamp;
        try {
            sender.send(ledgerId, amount, CoopCreditTransfer.REASON_COMMISSION
                    + ":salary:" + monthTimestamp);
            remember(paidMonths, monthTimestamp);
            CoopLog.info(CoopCommissionRewardSync.class,
                    "Coop commission stipend granted amount=" + amount
                            + " faction=" + commission.factionId() + " month=" + monthTimestamp
                            + " ledger=" + ledgerId);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopCommissionRewardSync.class,
                    "Coop commission stipend grant failed amount=" + amount
                            + " month=" + monthTimestamp, ex);
        }
    }

    /**
     * Host pre-reconcile: grant the guest what the commission would have paid for its battle.
     *
     * <p>Must run before {@link coop.combat.CoopBattleResultReconciler} applies the result: the
     * destroyed host fleets (and the pre-battle rosters of survivors) are what the calculation
     * reads, and the reconciler despawns or rewrites them.
     */
    public void onGuestBattleResult(String sessionId, String guestPlayerId,
                                    CoopBattleResult result) {
        if (sessionId == null || sessionId.isBlank() || result == null
                || result.battleId().isEmpty() || paidBattles.contains(result.battleId())) {
            return;
        }
        Commission commission = captureCommission();
        if (commission == null) {
            return;
        }
        List<ShipAPI.HullSize> losses;
        try {
            losses = world.hostileLosses(commission, result);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopCommissionRewardSync.class,
                    "Coop commission bounty could not read battle losses battleId="
                            + result.battleId(), ex);
            return;
        }
        int amount = computeBattleBounty(commission.baseBounty(), losses);
        if (amount <= 0) {
            return;
        }
        String ledgerId = sessionId + "-commission-battle-"
                + CoopChecksum.sha256Text(result.battleId());
        try {
            sender.send(ledgerId, amount, CoopCreditTransfer.REASON_COMMISSION
                    + ":battle:" + result.battleId());
            remember(paidBattles, result.battleId());
            CoopLog.info(CoopCommissionRewardSync.class,
                    "Coop commission bounty granted amount=" + amount + " faction="
                            + commission.factionId() + " battleId=" + result.battleId()
                            + " guest=" + (guestPlayerId == null ? "" : guestPlayerId)
                            + " ledger=" + ledgerId);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopCommissionRewardSync.class,
                    "Coop commission bounty grant failed battleId=" + result.battleId(), ex);
        }
    }

    /** Session teardown: the next session's months and battles are new events. */
    public void reset() {
        paidMonths.clear();
        paidBattles.clear();
    }

    /**
     * Vanilla's formula: one {@code baseBounty} per point of hull size lost by a hostile fleet.
     * The guest is the player side of its own battle, so the involvement fraction is 1.
     */
    public static int computeBattleBounty(float baseBounty, List<ShipAPI.HullSize> losses) {
        if (baseBounty <= 0f || losses == null || losses.isEmpty()) {
            return 0;
        }
        float total = 0f;
        for (ShipAPI.HullSize size : losses) {
            if (size != null) {
                total += Misc.getSizeNum(size);
            }
        }
        long amount = Math.round((double) baseBounty * (double) total);
        if (amount <= 0L) {
            return 0;
        }
        return (int) Math.min(amount, CoopMessages.MAX_CREDITS_GRANT);
    }

    private Commission captureCommission() {
        try {
            return world.captureCommission();
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopCommissionRewardSync.class,
                    "Coop could not read the host commission", ex);
            return null;
        }
    }

    private static <T> void remember(Set<T> set, T value) {
        set.add(value);
        if (set.size() > MAX_REMEMBERED_EVENTS) {
            set.remove(set.iterator().next());
        }
    }

    // ---- Live host world -----------------------------------------------------------------------

    static final class LiveWorld implements World {

        @Override
        public Commission captureCommission() {
            SectorAPI sector = sectorOrNull();
            if (sector == null || sector.getIntelManager() == null) {
                return null;
            }
            for (IntelInfoPlugin plugin : sector.getIntelManager().getIntel(
                    FactionCommissionIntel.class)) {
                if (!(plugin instanceof FactionCommissionIntel intel)) {
                    continue;
                }
                if (intel.isEnded() || intel.isEnding()) {
                    continue;
                }
                FactionAPI faction = intel.getFaction();
                int stipend = (int) Math.min(
                        Math.max(0L, Math.round((double) intel.computeStipend())),
                        CoopMessages.MAX_CREDITS_GRANT);
                return new Commission(faction == null ? "" : faction.getId(),
                        stipend, CommissionHandles.baseBounty(intel));
            }
            return null;
        }

        @Override
        public List<ShipAPI.HullSize> hostileLosses(Commission commission,
                                                    CoopBattleResult result) {
            if (commission == null || result == null) {
                return List.of();
            }
            try {
                SectorAPI sector = sectorOrNull();
                if (sector == null) {
                    return List.of();
                }
                FactionAPI faction = sector.getFaction(commission.factionId());
                if (faction == null) {
                    return List.of();
                }
                Map<String, CampaignFleetAPI> fleets = indexFleets(sector);
                Set<String> counted = new HashSet<>();
                List<ShipAPI.HullSize> losses = new ArrayList<>();
                for (String fleetId : result.destroyedFleetIds()) {
                    if (!counted.add(fleetId)) {
                        continue;
                    }
                    CampaignFleetAPI fleet = fleets.get(fleetId);
                    if (!paysBounty(faction, fleet)) {
                        continue;
                    }
                    addAllLosses(losses, fleet);
                }
                for (CoopBattleResult.SurvivingFleet survivor : result.survivingFleets()) {
                    if (!counted.add(survivor.coopFleetId())) {
                        continue;
                    }
                    CampaignFleetAPI fleet = fleets.get(survivor.coopFleetId());
                    if (!paysBounty(faction, fleet)) {
                        continue;
                    }
                    addMissingLosses(losses, fleet, survivor.members());
                }
                return losses;
            } catch (RuntimeException | LinkageError ex) {
                CoopLog.warn(CoopCommissionRewardSync.class,
                        "Coop could not compute commission losses battleId="
                                + (result == null ? "" : result.battleId()), ex);
                return List.of();
            }
        }

        private static boolean paysBounty(FactionAPI commissionFaction, CampaignFleetAPI fleet) {
            if (fleet == null || fleet.getFaction() == null || commissionFaction == null) {
                return false;
            }
            try {
                if (fleet.getFaction().getCustomBoolean("noBountyForDefeating")) {
                    return false;
                }
                return commissionFaction.isHostileTo(fleet.getFaction());
            } catch (RuntimeException | LinkageError ex) {
                return false;
            }
        }

        private static void addAllLosses(List<ShipAPI.HullSize> out, CampaignFleetAPI fleet) {
            if (fleet == null || fleet.getFleetData() == null) {
                return;
            }
            for (FleetMemberAPI member : fleet.getFleetData().getMembersListCopy()) {
                addHullSize(out, member);
            }
        }

        private static void addMissingLosses(List<ShipAPI.HullSize> out, CampaignFleetAPI fleet,
                                             List<CoopFleetSnapshot.Member> survivors) {
            if (fleet == null || fleet.getFleetData() == null) {
                return;
            }
            Map<String, Integer> survivedByHull = new HashMap<>();
            for (CoopFleetSnapshot.Member member : survivors) {
                String hullId = member == null ? "" : member.hullId();
                survivedByHull.put(hullId, survivedByHull.getOrDefault(hullId, 0) + 1);
            }
            for (FleetMemberAPI member : fleet.getFleetData().getMembersListCopy()) {
                String hullId = member == null || member.getHullSpec() == null
                        ? "" : member.getHullSpec().getHullId();
                int remaining = survivedByHull.getOrDefault(hullId, 0);
                if (remaining > 0) {
                    survivedByHull.put(hullId, remaining - 1);
                } else {
                    addHullSize(out, member);
                }
            }
        }

        private static void addHullSize(List<ShipAPI.HullSize> out, FleetMemberAPI member) {
            if (member == null || member.getHullSpec() == null) {
                return;
            }
            try {
                out.add(member.getHullSpec().getHullSize());
            } catch (RuntimeException | LinkageError ex) {
                // A half-built member is not a reason to lose the rest of the battle's bounty.
            }
        }

        private static Map<String, CampaignFleetAPI> indexFleets(SectorAPI sector) {
            Map<String, CampaignFleetAPI> out = new HashMap<>();
            CoopLocations.forEach(sector, location -> {
                List<CampaignFleetAPI> fleets = location.getFleets();
                if (fleets == null) {
                    return;
                }
                for (CampaignFleetAPI fleet : fleets) {
                    if (fleet != null && fleet.getId() != null) {
                        out.put(fleet.getId(), fleet);
                    }
                }
            });
            return out;
        }
    }

    private static SectorAPI sectorOrNull() {
        try {
            return Global.getSector();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    // ---- Sandbox-safe access to the one protected rate -----------------------------------------

    private static final class CommissionHandles {
        private static volatile boolean resolved;
        private static MethodHandle baseBountyGetter;

        private static void ensureResolved() {
            if (resolved) {
                return;
            }
            resolved = true;
            try {
                MethodHandles.Lookup priv = MethodHandles.privateLookupIn(
                        FactionCommissionIntel.class, MethodHandles.lookup());
                baseBountyGetter = priv.findGetter(FactionCommissionIntel.class,
                        "baseBounty", float.class);
            } catch (Throwable ex) {
                CoopLog.warn(CoopCommissionRewardSync.class,
                        "Could not read FactionCommissionIntel.baseBounty; using settings formula", ex);
            }
        }

        private static float baseBounty(FactionCommissionIntel intel) {
            ensureResolved();
            if (baseBountyGetter != null) {
                try {
                    return (float) baseBountyGetter.invoke(intel);
                } catch (Throwable ex) {
                    CoopLog.warn(CoopCommissionRewardSync.class,
                            "FactionCommissionIntel.baseBounty lookup failed", ex);
                }
            }
            return settingsBaseBounty();
        }

        /** The exact expression in {@code FactionCommissionIntel}'s constructor. */
        private static float settingsBaseBounty() {
            try {
                float mult = Misc.isExtended()
                        ? Global.getSettings().getFloat("ext_commissionBountyMult") : 1f;
                return Global.getSettings().getFloat("factionCommissionBounty") * mult;
            } catch (RuntimeException | LinkageError ex) {
                return 0f;
            }
        }
    }
}
