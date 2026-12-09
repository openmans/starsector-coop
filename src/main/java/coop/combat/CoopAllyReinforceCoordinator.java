package coop.combat;

import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import coop.campaign.CoopDelimited;
import coop.config.CoopOptionsPolicy;
import coop.config.CoopOptionsRegistry;
import coop.fleet.CoopMirrorTags;
import coop.util.CoopLog;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Interactive partner battle reinforcement coordinator supporting configurable range up to
 * {@value #DEFAULT_JOIN_RANGE_SU} su (up to 10,000 su via {@code coop.allyJoinRange}) without
 * expanding vanilla's global {@code battleJoinRange} for enemy NPC fleets.
 *
 * <p>When a player opens a pre-battle encounter and a partner is in the same star system within
 * {@code coop.allyJoinRange}, the fighting side sends {@code ALLY_JOIN_OFFER}. The partner chooses:
 * <ul>
 *   <li>{@link JoinChoice#JOIN_LIVE_COMBAT} — join with their fleet and pilot a ship directly.</li>
 *   <li>{@link JoinChoice#JOIN_AI} — join with their fleet under AI officers and watch the battle as
 *       an arena observer.</li>
 *   <li>{@link JoinChoice#DECLINE} — stay out of this battle.</li>
 * </ul>
 *
 * <p>Since 0.4.5 the reply also carries a {@link CoopAllyDeployFilter.ShipScope}: the invitation
 * asks "only the flagship" (the default — one hull, the one the guest is flying) or "the whole
 * combat fleet". The choice is a trailing wire field, so a reply from an older peer decodes to
 * {@code WHOLE_FLEET}, exactly the behaviour it had.
 */
public final class CoopAllyReinforceCoordinator {

    public static final int MIN_JOIN_RANGE_SU = 700;
    public static final int DEFAULT_JOIN_RANGE_SU = 3000;
    public static final int MAX_JOIN_RANGE_SU = 10000;
    public static final long OFFER_TIMEOUT_MILLIS = 30_000L;

    public enum JoinChoice {
        JOIN_LIVE_COMBAT,
        JOIN_AI,
        DECLINE;

        public boolean joinsBattle() {
            return this != DECLINE;
        }
    }

    public record JoinOffer(String offerId, String fighterPlayerId, String fighterName,
                            String enemySummary, int distanceSu,
                            long createdAtMillis, String recipientPlayerId) {

        /** The pre-R5 shape: a broadcast invitation that names no particular recipient. */
        public JoinOffer(String offerId, String fighterPlayerId, String fighterName,
                         String enemySummary, int distanceSu, long createdAtMillis) {
            this(offerId, fighterPlayerId, fighterName, enemySummary, distanceSu, createdAtMillis, "");
        }

        public JoinOffer {
            offerId = clean(offerId);
            fighterPlayerId = clean(fighterPlayerId);
            recipientPlayerId = clean(recipientPlayerId);
            fighterName = fighterName == null || fighterName.isBlank() ? "Partner" : fighterName.trim();
            enemySummary = enemySummary == null || enemySummary.isBlank() ? "hostile fleet" : enemySummary.trim();
            distanceSu = Math.max(0, distanceSu);
        }
    }

    /**
     * One mirror fleet the fighting side may invite: whose it is and how far away it sits. The
     * offer planner works on these rather than on {@code CampaignFleetAPI}, which is what makes the
     * fan-out decision testable without a sector.
     */
    public record JoinTarget(String playerId, float distanceSu) {
        public JoinTarget {
            playerId = clean(playerId);
            distanceSu = Math.max(0f, distanceSu);
        }
    }

    /**
     * A reply to an invitation.
     *
     * <p>{@code scope} and {@code flagshipHullId} are trailing wire fields added for "only the
     * flagship" (0.4.5). An old peer's three-field body still decodes — it simply carries the
     * historical {@link CoopAllyDeployFilter.ShipScope#WHOLE_FLEET} and no flagship — so a mixed
     * session never fails to parse a reply and never silently changes the old behaviour.
     */
    public record JoinReply(String offerId, String partnerPlayerId, JoinChoice choice,
                            CoopAllyDeployFilter.ShipScope scope, String flagshipHullId) {
        public JoinReply {
            offerId = clean(offerId);
            partnerPlayerId = clean(partnerPlayerId);
            Objects.requireNonNull(choice, "choice");
            scope = scope == null ? CoopAllyDeployFilter.ShipScope.WHOLE_FLEET : scope;
            flagshipHullId = clean(flagshipHullId);
        }

        /** The pre-0.4.5 shape: no ship-count choice, i.e. the whole fleet. */
        public JoinReply(String offerId, String partnerPlayerId, JoinChoice choice) {
            this(offerId, partnerPlayerId, choice,
                    CoopAllyDeployFilter.ShipScope.WHOLE_FLEET, "");
        }
    }

    /**
     * What the fighting side did with an accepted invitation. The three failure outcomes exist
     * because the old handler simply returned: the guest had accepted, was told locally that it was
     * "joining", and then heard nothing at all — indistinguishable from a join that is still
     * travelling. {@link #DECLINED} is sent as well, so both sides' logs carry the same verdict.
     */
    public enum JoinOutcome {
        /** The mirror fleet is in the fight; the detail carries how many of its ships are in the sim. */
        JOINED,
        /** The fight was already over (or never existed) on the fighting side. */
        NO_BATTLE,
        /** No mirror fleet for the replier could be found in the fighting side's location. */
        NO_MIRROR,
        /** The mirror exists but the battle refused to take it (already engaged elsewhere, threw). */
        JOIN_FAILED,
        /**
         * R7.0: the battle runs under the 3D Sector mod, where the co-op live arena has nothing it
         * can fly. The fleet was not pulled in and no live piloting was started; the guest prints
         * the same line the host's own feed carries.
         */
        LIVE_3D_UNAVAILABLE,
        /** The replier declined; the fighting side acknowledges it so the guest's line can settle. */
        DECLINED;

        public boolean joined() {
            return this == JOINED;
        }
    }

    /** {@code offerId|outcome|detail} — the {@code ALLY_JOIN_RESULT} body. */
    public record JoinResult(String offerId, JoinOutcome outcome, String detail) {
        public JoinResult {
            offerId = clean(offerId);
            Objects.requireNonNull(outcome, "outcome");
            detail = detail == null ? "" : detail.trim();
        }
    }

    private final Map<String, JoinOffer> outgoingOffers = new LinkedHashMap<>();
    private boolean liveCombatRequested;
    private long nextOfferCounter;

    /** Reads the active host policy value for {@code coop.allyJoinRange}, clamped to 700..10000. */
    public static int configuredJoinRangeSu() {
        try {
            String raw = CoopOptionsPolicy.appliedOrDefault(CoopOptionsRegistry.ALLY_JOIN_RANGE);
            return clampRange(Integer.parseInt(raw.trim()));
        } catch (RuntimeException | LinkageError ex) {
            return DEFAULT_JOIN_RANGE_SU;
        }
    }

    public static int clampRange(int su) {
        return Math.max(MIN_JOIN_RANGE_SU, Math.min(MAX_JOIN_RANGE_SU, su));
    }

    /** True when a partner in the same location is within the configured reinforcement radius. */
    public static boolean isWithinJoinRange(float distanceSu, int configuredRangeSu) {
        return !Float.isNaN(distanceSu)
                && distanceSu >= 0f
                && distanceSu <= clampRange(configuredRangeSu);
    }

    /**
     * R5-2 M3: every mirror fleet inside the radius, nearest first, one entry per player. This is
     * the fan-out rule: the old code stopped at the first mirror, so with two guests the second one
     * was never asked. A duplicate owner (two mirrors of the same player, which the fleet mirror
     * should never produce) keeps its nearer fleet only.
     */
    public static List<JoinTarget> joinOfferTargets(List<JoinTarget> mirrors, int configuredRangeSu) {
        if (mirrors == null || mirrors.isEmpty()) {
            return List.of();
        }
        int range = clampRange(configuredRangeSu);
        Map<String, JoinTarget> nearestByPlayer = new LinkedHashMap<>();
        for (JoinTarget target : mirrors) {
            if (target == null || !isWithinJoinRange(target.distanceSu(), range)) {
                continue;
            }
            JoinTarget previous = nearestByPlayer.get(target.playerId());
            if (previous == null || target.distanceSu() < previous.distanceSu()) {
                nearestByPlayer.put(target.playerId(), target);
            }
        }
        List<JoinTarget> ordered = new ArrayList<>(nearestByPlayer.values());
        ordered.sort(Comparator.comparingDouble(JoinTarget::distanceSu));
        return ordered;
    }

    public synchronized JoinOffer createOffer(String fighterPlayerId, String fighterName,
                                              String enemySummary, float distanceSu,
                                              long nowMillis) {
        return createOffer(fighterPlayerId, "", fighterName, enemySummary, distanceSu, nowMillis);
    }

    /**
     * R5-2 M3: one invitation addressed to {@code recipientPlayerId}. The recipient is carried in
     * the offer (as a trailing wire field old peers ignore) so the offer ledger can account for it
     * per player instead of treating every outstanding invitation as the same one.
     */
    public synchronized JoinOffer createOffer(String fighterPlayerId, String recipientPlayerId,
                                              String fighterName, String enemySummary,
                                              float distanceSu, long nowMillis) {
        nextOfferCounter++;
        String id = "ally-offer-" + nextOfferCounter + "-" + nowMillis;
        JoinOffer offer = new JoinOffer(id, fighterPlayerId, fighterName, enemySummary,
                Math.round(Math.max(0f, distanceSu)), nowMillis, recipientPlayerId);
        outgoingOffers.put(id, offer);
        return offer;
    }

    public synchronized JoinOffer consumeOutgoingOffer(String offerId) {
        return consumeOutgoingOffer("", offerId);
    }

    /**
     * Consumes the offer matching BOTH the replier and the offer id. A named offer only answers to
     * the player it was addressed to, so a third guest cannot retire somebody else's invitation by
     * quoting its id.
     */
    public synchronized JoinOffer consumeOutgoingOffer(String playerId, String offerId) {
        JoinOffer offer = outgoingOffers.get(clean(offerId));
        if (offer == null) {
            return null;
        }
        String player = clean(playerId);
        if (!player.isEmpty() && !offer.recipientPlayerId().isEmpty()
                && !offer.recipientPlayerId().equals(player)) {
            return null;
        }
        outgoingOffers.remove(offer.offerId());
        return offer;
    }

    /**
     * True while {@code playerId} still has an unanswered invitation. A pre-R5 anonymous offer
     * counts for everybody (it was a broadcast); a named one counts only for its recipient, which
     * is what lets the second guest be invited while the first one's dialog is still open.
     */
    public synchronized boolean hasOutstandingOfferFor(String playerId) {
        String player = clean(playerId);
        if (player.isEmpty()) {
            return !outgoingOffers.isEmpty();
        }
        for (JoinOffer offer : outgoingOffers.values()) {
            if (offer.recipientPlayerId().isEmpty() || offer.recipientPlayerId().equals(player)) {
                return true;
            }
        }
        return false;
    }

    public synchronized void expireStaleOffers(long nowMillis) {
        outgoingOffers.entrySet().removeIf(
                e -> nowMillis - e.getValue().createdAtMillis() >= OFFER_TIMEOUT_MILLIS);
    }

    public synchronized boolean hasPendingOutgoingOffers() {
        return !outgoingOffers.isEmpty();
    }

    /** Records the local partner's choice when replying to an inbound {@link JoinOffer}. */
    public synchronized void noteLocalChoice(JoinChoice choice) {
        liveCombatRequested = (choice == JoinChoice.JOIN_LIVE_COMBAT);
    }

    public synchronized boolean isLiveCombatRequested() {
        return liveCombatRequested;
    }

    public synchronized void clearBattleEnd() {
        liveCombatRequested = false;
    }

    public synchronized void reset() {
        outgoingOffers.clear();
        liveCombatRequested = false;
    }

    /**
     * Pulls {@code partnerMirror} directly onto the local player's side of {@code battle} via
     * {@link BattleAPI#join(CampaignFleetAPI)}, working at any distance up to
     * {@code coop.allyJoinRange} (e.g. 3000 su) without altering global NPC {@code battleJoinRange}.
     */
    public static boolean joinMirrorIntoBattle(BattleAPI battle, CampaignFleetAPI partnerMirror) {
        if (battle == null || partnerMirror == null) {
            return false;
        }
        try {
            if (partnerMirror.getBattle() == battle) {
                // Already in the fight the owner asked for: keep the per-battle consent stamp fresh.
                stampEngagementConsent(partnerMirror);
                return true;
            }
            if (partnerMirror.getBattle() != null) {
                return false;
            }
            MemoryAPI mem = partnerMirror.getMemoryWithoutUpdate();
            if (mem != null) {
                mem.unset(MemFlags.FLEET_IGNORES_OTHER_FLEETS);
            }
            battle.join(partnerMirror);
            boolean joined = partnerMirror.getBattle() == battle;
            if (joined) {
                // R13: the owner's explicit join is the one thing that lets a mirror fight in a
                // battle. Without this stamp the ally-mirror surface holds (and the threat watcher
                // ejects) so vanilla can never resolve an engagement the owner did not choose.
                stampEngagementConsent(partnerMirror);
                CoopLog.info(CoopAllyReinforceCoordinator.class,
                        "Coop pulled partner mirror " + partnerMirror.getName()
                                + " into active battle via interactive ally join");
            }
            return joined;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopAllyReinforceCoordinator.class,
                    "Coop could not join partner mirror into battle", ex);
            return false;
        }
    }

    /** The owner's explicit decision for exactly this battle; cleared when the battle ends. */
    private static void stampEngagementConsent(CampaignFleetAPI partnerMirror) {
        try {
            MemoryAPI memory = partnerMirror.getMemoryWithoutUpdate();
            if (memory != null) {
                memory.set(CoopMirrorTags.ENGAGEMENT_CONSENT_FLAG, true);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // An unstampable mirror is held, never simulated: the safe direction.
        }
    }

    public static String encodeOffer(JoinOffer offer) {
        Objects.requireNonNull(offer, "offer");
        return CoopDelimited.field(offer.offerId()) + "|"
                + CoopDelimited.field(offer.fighterPlayerId()) + "|"
                + CoopDelimited.field(offer.fighterName()) + "|"
                + CoopDelimited.field(offer.enemySummary()) + "|"
                + offer.distanceSu() + "|"
                + offer.createdAtMillis() + "|"
                + CoopDelimited.field(offer.recipientPlayerId());
    }

    public static JoinOffer decodeOffer(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        List<String> f = CoopDelimited.split(body);
        if (f.size() < 6) {
            return null;
        }
        try {
            // The recipient is a trailing field so a pre-R5 six-field offer still decodes: an old
            // peer's broadcast is exactly the anonymous invitation this file still supports.
            String recipient = f.size() >= 7 ? f.get(6) : "";
            return new JoinOffer(
                    f.get(0),
                    f.get(1),
                    f.get(2),
                    f.get(3),
                    Integer.parseInt(f.get(4).trim()),
                    Long.parseLong(f.get(5).trim()),
                    recipient);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    public static String encodeReply(JoinReply reply) {
        Objects.requireNonNull(reply, "reply");
        return CoopDelimited.field(reply.offerId()) + "|"
                + CoopDelimited.field(reply.partnerPlayerId()) + "|"
                + reply.choice().name() + "|"
                + reply.scope().name() + "|"
                + CoopDelimited.field(reply.flagshipHullId());
    }

    public static JoinReply decodeReply(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        List<String> f = CoopDelimited.split(body);
        if (f.size() < 3) {
            return null;
        }
        try {
            String rawChoice = f.get(2).trim();
            // Legacy wire words: a pre-R5 peer still says JOIN_WINGMAN for live piloting, and a peer
            // from the removed tactical-map build says JOIN_TACTICAL. The map no longer exists, so
            // that choice degrades to the AI-ally observer join: the fleet still enters the fight.
            JoinChoice choice = switch (rawChoice) {
                case "JOIN_WINGMAN" -> JoinChoice.JOIN_LIVE_COMBAT;
                case "JOIN_TACTICAL" -> JoinChoice.JOIN_AI;
                default -> JoinChoice.valueOf(rawChoice);
            };
            // Pre-0.4.5 replies stop at the choice: absent scope means "no preference was expressed",
            // which is the whole-fleet behaviour they had. The flagship hull is a best-effort hint
            // used only when the scope is FLAGSHIP_ONLY.
            CoopAllyDeployFilter.ShipScope scope = f.size() >= 4
                    ? CoopAllyDeployFilter.ShipScope.of(f.get(3)) : CoopAllyDeployFilter.ShipScope.WHOLE_FLEET;
            String flagshipHullId = f.size() >= 5 ? f.get(4) : "";
            return new JoinReply(f.get(0), f.get(1), choice, scope, flagshipHullId);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    public static String encodeResult(JoinResult result) {
        Objects.requireNonNull(result, "result");
        return CoopDelimited.field(result.offerId()) + "|"
                + result.outcome().name() + "|"
                + CoopDelimited.field(result.detail());
    }

    /**
     * Reads an {@code ALLY_JOIN_RESULT} body. An outcome this build does not know is {@code null}
     * rather than an exception: a newer peer's vocabulary must not turn into a failed dispatch.
     */
    public static JoinResult decodeResult(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        List<String> f = CoopDelimited.split(body);
        if (f.size() < 2) {
            return null;
        }
        try {
            JoinOutcome outcome = JoinOutcome.valueOf(f.get(1).trim());
            return new JoinResult(f.get(0), outcome, f.size() >= 3 ? f.get(2) : "");
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String clean(String s) {
        return s == null ? "" : s.trim();
    }
}
