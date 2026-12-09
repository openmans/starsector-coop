package coop.fleet;

import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.combat.CoopAllyBattleJoin;
import coop.combat.CoopAllyBattleOutcome;
import coop.combat.CoopEngagementConsent;
import coop.util.CoopLog;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Phase 33: watches one <em>player</em> mirror's battle and turns the two edges into the records the
 * owner needs — a {@link CoopAllyBattleJoin} when the engine pulls the mirror into a fight, and a
 * {@link CoopAllyBattleOutcome} when that fight lets go.
 *
 * <p><b>Why a freeze and not a diff (spike, 2026-09-20).</b> Both fights in the spike came back with
 * a post-battle roster identical to the pre-battle one to three decimals, CR included, on ships that
 * had visibly fought. {@code CoopFleetMirror.updateMemberState} writes every member's hull fraction
 * and CR from the owner's snapshot several times a second, so the engine's post-battle numbers were
 * overwritten inside a frame of the battle ending. Nothing can be diffed after the fact; the writes
 * have to stop for the duration. {@link #frozen()} is that stop, and it stays true after the battle
 * ends until the outcome has been taken, because the read happens on the first frame the engine
 * reports no battle and the snapshot that would erase it arrives on the same frame.
 *
 * <p><b>Edges, never frame counts.</b> The guest's per-frame mirror pass does not run while a
 * blocking screen owns the campaign — the spike's join line landed only after the encounter dialog
 * closed, 1.8 s before its {@code BATTLE_BEGIN}, while the host's came 24 s earlier with the dialog
 * still open. Everything here keys on {@code getBattle()} changing, so a pass that does not run for
 * twenty seconds costs nothing but the timestamp on a log line.
 *
 * <p>Nothing here may abort a frame: every engine read is wrapped, and a read that fails leaves the
 * tracker in the state it was in rather than half a record.
 *
 * <p><b>Consent (R13 live defect, 0.6.5).</b> A mirror battle is only the owner's fight when the
 * owner decided it. The fleet carries {@link CoopMirrorTags#ENGAGEMENT_CONSENT_FLAG}, written when the
 * owner accepted an ally join and cleared when the battle ends; with no stamp the tracker reports
 * nothing at all — no join, no freeze, no result — so a fight that vanilla resolves between two AI
 * fleets can never cost a fleet whose owner never chose it. See {@link CoopEngagementConsent}.
 */
final class CoopAllyBattleTracker {

    /**
     * The battle this tracker has already raised a join for, by identity. Identity rather than
     * {@code equals} because two consecutive battles could compare equal and the second would then
     * go unreported.
     */
    private Object observedBattle;
    /** Sender-side ids of the ships the mirror took into the battle, for the destroyed diff. */
    private List<String> preBattleSenderIds = List.of();
    /**
     * The subset of {@link #preBattleSenderIds} that could come back as a wreck: everything except
     * fighters, which vanilla never offers for recovery. Read once at the join edge because the
     * members themselves are gone by the time the outcome is composed.
     */
    private List<String> preBattleRecoverableIds = List.of();
    private CoopAllyBattleJoin pendingJoin;
    private final Deque<CoopAllyBattleOutcome> pendingOutcomes = new ArrayDeque<>();
    /** The battle this tracker has already reported as held for the owner's decision (log once). */
    private Object heldBattle;

    /**
     * Polls the mirror's battle. Idempotent and safe to call more than once per frame: it acts only
     * on the two edges.
     *
     * @param mirror        the partner's mirror fleet on this engine
     * @param ownerPlayerId the player whose real fleet pays for what happens in there
     * @param senderIdsByEngineId engine member id to the owner-side id the roster snapshot carried,
     *                            as {@code CoopFleetMirror.rebuildRoster} filled it
     */
    void poll(CampaignFleetAPI mirror, String ownerPlayerId, Map<String, String> senderIdsByEngineId) {
        if (mirror == null) {
            return;
        }
        BattleAPI battle;
        try {
            battle = mirror.getBattle();
        } catch (RuntimeException | LinkageError ignored) {
            // A mirror that cannot answer for its battle is not evidence that it left one.
            return;
        }
        if (battle == null) {
            if (observedBattle != null) {
                noteBattleEnded(mirror, ownerPlayerId, senderIdsByEngineId);
            }
            heldBattle = null;
            clearConsent(mirror);
            return;
        }
        if (battle == observedBattle) {
            return;
        }
        // R13 live defect: an engagement the owner never decided on is not the owner's fight. The
        // mirror carries a per-battle consent stamp written only by an explicit decision (the ally
        // join the owner accepted); a standing toggle is not one. Reading a join or a result out of
        // an undecided battle is how a fight resolved itself and cost a fleet whose owner was not
        // even looking, so the tracker reports nothing at all and leaves the fleet to its owner's
        // snapshots while CoopNpcThreatWatcher holds it in the battle.
        if (CoopEngagementConsent.holdsFleetsEngaged(consent(mirror))) {
            if (observedBattle != null) {
                noteBattleEnded(mirror, ownerPlayerId, senderIdsByEngineId);
            }
            if (heldBattle != battle) {
                heldBattle = battle;
                CoopLog.info(CoopAllyBattleTracker.class, "Coop held an ally mirror engagement owner="
                        + ownerPlayerId + " enemy='" + enemySummary(mirror, battle) + "': the owner"
                        + " has not decided this fight, so no join and no result leave this side");
            }
            return;
        }
        heldBattle = null;
        if (observedBattle != null) {
            // A new battle object before this poll ever saw the old one go null: the engine can chain
            // an encounter straight into the next (a pursuit that catches its target, a second fleet
            // engaging on the same frame). Close the first one out first, so its result is not lost
            // under the second join. Completed results remain queued if another poll runs before the
            // pump takes them.
            noteBattleEnded(mirror, ownerPlayerId, senderIdsByEngineId);
        }
        noteBattleJoined(mirror, battle, ownerPlayerId, senderIdsByEngineId);
    }

    /**
     * True while the owner's snapshot must not touch this mirror's member state or roster. Covers the
     * battle itself and the window between the battle ending and the outcome being taken.
     */
    boolean frozen() {
        return observedBattle != null || !pendingOutcomes.isEmpty();
    }

    /** The join to send, or null. Returned once. */
    CoopAllyBattleJoin takeJoin() {
        CoopAllyBattleJoin join = pendingJoin;
        pendingJoin = null;
        return join;
    }

    /**
     * The oldest outcome to send, or null. Returned once. The owner's snapshots may drive the mirror
     * again once every completed result has been taken and no newer battle is active.
     */
    CoopAllyBattleOutcome takeOutcome() {
        return pendingOutcomes.pollFirst();
    }

    /**
     * Drops everything without producing a record. The mirror was disposed or the session reset while
     * this was frozen, so there is nobody left to tell and nothing left to freeze.
     */
    void reset() {
        observedBattle = null;
        preBattleSenderIds = List.of();
        preBattleRecoverableIds = List.of();
        pendingJoin = null;
        pendingOutcomes.clear();
        heldBattle = null;
    }

    /**
     * The owner's decision about the engagement this mirror is in, read off the fleet's per-battle
     * consent stamp. Anything unreadable is {@link CoopEngagementConsent.Choice#PENDING} — held, never
     * simulated — because the failure mode of guessing "consented" is a fight resolved behind the
     * owner's back with their ships in it.
     */
    private static CoopEngagementConsent.Choice consent(CampaignFleetAPI mirror) {
        try {
            MemoryAPI memory = mirror.getMemoryWithoutUpdate();
            return CoopEngagementConsent.observed(memory != null
                    && memory.getBoolean(CoopMirrorTags.ENGAGEMENT_CONSENT_FLAG));
        } catch (RuntimeException | LinkageError ignored) {
            return CoopEngagementConsent.Choice.PENDING;
        }
    }

    /** Consent is one battle long: the next engagement starts undecided again. */
    private static void clearConsent(CampaignFleetAPI mirror) {
        try {
            MemoryAPI memory = mirror.getMemoryWithoutUpdate();
            if (memory != null && memory.contains(CoopMirrorTags.ENGAGEMENT_CONSENT_FLAG)) {
                memory.unset(CoopMirrorTags.ENGAGEMENT_CONSENT_FLAG);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // A mirror that cannot answer for its memory cannot be holding a stale stamp either.
        }
    }

    private void noteBattleJoined(CampaignFleetAPI mirror, BattleAPI battle, String ownerPlayerId,
                                  Map<String, String> senderIdsByEngineId) {
        observedBattle = battle;
        preBattleSenderIds = new ArrayList<>(liveSenderIds(mirror, senderIdsByEngineId));
        preBattleRecoverableIds = recoverableIds(mirror, senderIdsByEngineId);
        pendingJoin = new CoopAllyBattleJoin(ownerPlayerId, enemySummary(mirror, battle));
        CoopLog.info(CoopAllyBattleTracker.class, "Coop ally mirror pulled into a battle owner="
                + ownerPlayerId + " against='" + pendingJoin.enemySummary() + "' ships="
                + preBattleSenderIds.size() + "; the owner's snapshot is frozen off this mirror until"
                + " the result is read");
    }

    /**
     * The one roster read of the whole feature. Everything still in {@code FleetData} is a survivor
     * at the hull fraction and CR the engine left it at; everything the mirror took in and did not
     * bring out is destroyed.
     *
     * <p>A ship the mirror was never built with cannot appear in either list: the owner addresses its
     * fleet by its own member ids, and an engine-side id this mapping does not know is a ship the
     * owner cannot act on.
     */
    private void noteBattleEnded(CampaignFleetAPI mirror, String ownerPlayerId,
                                 Map<String, String> senderIdsByEngineId) {
        observedBattle = null;
        List<CoopAllyBattleOutcome.Survivor> survivors = new ArrayList<>();
        Set<String> survived = new HashSet<>();
        try {
            for (FleetMemberAPI member : mirror.getFleetData().getMembersListCopy()) {
                CoopAllyBattleOutcome.Survivor survivor = survivorOf(member, senderIdsByEngineId);
                if (survivor == null) {
                    continue;
                }
                survivors.add(survivor);
                survived.add(survivor.memberId());
            }
        } catch (RuntimeException | LinkageError ex) {
            // Half a survivor list would read as "everything unnamed is destroyed" on the owner, so
            // an unreadable roster produces no outcome. Earlier completed results stay queued.
            CoopLog.warn(CoopAllyBattleTracker.class, "Coop could not read the ally mirror's roster"
                    + " after the battle; no loss result goes to " + ownerPlayerId, ex);
            preBattleSenderIds = List.of();
            return;
        }
        List<String> destroyed = new ArrayList<>();
        List<String> recoverable = new ArrayList<>();
        for (String senderId : preBattleSenderIds) {
            if (!survived.contains(senderId)) {
                destroyed.add(senderId);
                if (preBattleRecoverableIds.contains(senderId)) {
                    recoverable.add(senderId);
                }
            }
        }
        pendingOutcomes.addLast(new CoopAllyBattleOutcome(ownerPlayerId, destroyed, survivors,
                recoverable));
        preBattleSenderIds = List.of();
        preBattleRecoverableIds = List.of();
        CoopLog.info(CoopAllyBattleTracker.class, "Coop ally mirror left its battle owner="
                + ownerPlayerId + " destroyed=" + destroyed.size() + " survivors=" + survivors.size()
                + "; the mirror stays frozen until the result is taken");
    }

    /**
     * The sender ids of the non-fighter ships in {@code mirror}, read at the join edge so the
     * outcome can name the wrecks the owner may recover. A ship the mapping does not know (the
     * mirror was not built from this roster) cannot be recovered on the owner's side either.
     */
    private static List<String> recoverableIds(CampaignFleetAPI mirror,
                                               Map<String, String> senderIdsByEngineId) {
        List<String> ids = new ArrayList<>();
        try {
            for (FleetMemberAPI member : mirror.getFleetData().getMembersListCopy()) {
                if (member == null || member.isFighterWing()) {
                    continue;
                }
                String senderId = senderIdsByEngineId.get(member.getId());
                if (senderId != null && !senderId.isEmpty()) {
                    ids.add(senderId);
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            // No list means no wrecks offered this battle; the losses themselves are unaffected.
            CoopLog.warn(CoopAllyBattleTracker.class,
                    "Coop could not read the ally mirror's roster for wreck recovery", ex);
            return List.of();
        }
        return List.copyOf(ids);
    }

    /** One surviving ship, or null when the engine will not name it or the mapping does not know it. */
    private static CoopAllyBattleOutcome.Survivor survivorOf(FleetMemberAPI member,
                                                             Map<String, String> senderIdsByEngineId) {
        if (member == null) {
            return null;
        }
        try {
            String senderId = senderIdsByEngineId.get(member.getId());
            if (senderId == null || senderId.isEmpty()) {
                return null;
            }
            return new CoopAllyBattleOutcome.Survivor(senderId,
                    member.getStatus().getHullFraction(), member.getRepairTracker().getCR());
        } catch (RuntimeException | LinkageError ignored) {
            // A ship that cannot report its own state is left out of the survivor list rather than
            // reported at a made-up number; the owner then keeps whatever it already had for it.
            return null;
        }
    }

    /** The owner-side ids of the ships the mirror holds right now, in roster order. */
    private static List<String> liveSenderIds(CampaignFleetAPI mirror,
                                              Map<String, String> senderIdsByEngineId) {
        List<String> ids = new ArrayList<>();
        try {
            for (FleetMemberAPI member : mirror.getFleetData().getMembersListCopy()) {
                if (member == null) {
                    continue;
                }
                String senderId = senderIdsByEngineId.get(member.getId());
                if (senderId != null && !senderId.isEmpty()) {
                    ids.add(senderId);
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // An unreadable pre-battle roster means no ship can be reported destroyed, which is the
            // conservative answer: the owner keeps every ship it has.
            return List.of();
        }
        return ids;
    }

    /**
     * What the owner's notice names as the enemy: the primary fleet of the side the mirror is not on.
     * Blank when the engine will not say, which the owner renders as a fight without a named
     * opponent rather than as no fight.
     */
    private static String enemySummary(CampaignFleetAPI mirror, BattleAPI battle) {
        try {
            List<CampaignFleetAPI> otherSide = battle.getOtherSideFor(mirror);
            if (otherSide == null || otherSide.isEmpty()) {
                return "";
            }
            CampaignFleetAPI primary = battle.getPrimary(otherSide);
            if (primary == null) {
                return "";
            }
            String name = primary.getName();
            return name == null ? "" : name;
        } catch (RuntimeException | LinkageError ignored) {
            return "";
        }
    }
}
