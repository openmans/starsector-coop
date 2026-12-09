package coop.combat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The "one hull, one ship, this battle" rule for a partner's mirror fleet, stated once and testable
 * without an engine.
 *
 * <p><b>Why a member-id set was not enough.</b> {@code CoopBattleBridge} used to remember the
 * <em>fleet member ids</em> it had already spawned. A mirror fleet, however, is rebuilt from its
 * snapshot by {@code CoopFleetMirror.rebuildRoster}, and every rebuild calls
 * {@code createFleetMember}, i.e. the same hull comes back under a <b>brand new</b> member id. Both
 * halves of the old idempotency check then fail at the same time: the latch holds ids that no longer
 * exist in the mirror, and the engine holds ships that report those same dead ids, so every hull of
 * the rebuilt roster looks "missing" again and is spawned a second time. That second ship is a
 * distinct {@code ShipAPI}, so the live authority announces it under a fresh netId and the joiner's
 * client builds a second puppet — the reported "my fleet deployed twice".
 *
 * <p><b>The key that survives the rebuild</b> is therefore not an id: it is
 * {@code (owner, hullId) -> how many of them this battle already has}. A rebuilt roster offers the
 * same hulls in the same quantities, so the counts match and nothing is spawned. A genuinely new
 * hull (another warship of a type the fleet did not have) raises the wanted count and is deployed —
 * the rule refuses duplicates without freezing the roster.
 *
 * <p>Ids are still latched: an exact id match is the cheapest and most precise answer, and it is
 * what keeps a dead hull from coming back. Hulls already in the engine are adopted into the count so
 * a hull some other path deployed (the battle reserves, an older build, vanilla's own deploy dialog)
 * is never counted as missing.
 *
 * <p>No engine class, no clock, no logging: every decision is a value the caller can log. See
 * {@code CoopMirrorDeployGuardTest} and {@code CoopBattleBridgeMirrorDeployTest}.
 */
public final class CoopMirrorDeployGuard {

    /** Why a selected hull is not spawned now. {@link #NONE} means "spawn it". */
    public enum Refusal {
        /** Nothing stands in the way: spawn this hull. */
        NONE("none"),
        /** A ship with this exact member id is already in the engine. */
        PRESENT("present"),
        /** This member id was already spawned into this battle. */
        ALREADY_SPAWNED("already-spawned"),
        /** This battle already holds as many hulls of this type for this owner as the roster offers. */
        HULL_COUNT_MET("hull-count-met"),
        /** Deliberately left in the partner's campaign fleet (civilian hull, or outside the scope). */
        SKIPPED("skipped");

        private final String logName;

        Refusal(String logName) {
            this.logName = logName;
        }

        /** The token this refusal is logged under; stable, greppable, never translated. */
        public String logName() {
            return logName;
        }
    }

    /**
     * One selected hull and the verdict on it. {@code hullId} is what the refusal is about, so the
     * caller's log line can name a ship a human recognises instead of an opaque member id.
     */
    public record Decision(String memberId, String hullId, Refusal refusal) {

        public Decision {
            memberId = memberId == null ? "" : memberId.trim();
            hullId = hullId == null ? "" : hullId.trim();
            refusal = refusal == null ? Refusal.NONE : refusal;
        }

        /** True when the caller may spawn this hull. */
        public boolean deploy() {
            return refusal == Refusal.NONE;
        }
    }

    /** Hulls of one type this battle already has, per owner; the rebuild-proof half of the rule. */
    private final Map<String, Integer> heldByOwnerHull = new LinkedHashMap<>();
    /** Same, for hulls deliberately left at home (civilian ships), so a rebuild does not re-log them. */
    private final Map<String, Integer> leftByOwnerHull = new LinkedHashMap<>();
    /** Member ids this battle spawned. */
    private final Set<String> spawnedIds = new LinkedHashSet<>();
    /** Member ids this battle deliberately left in the campaign. */
    private final Set<String> skippedIds = new LinkedHashSet<>();
    /** Engine-side hulls already adopted into the per-type count, so they are counted once. */
    private final Set<String> adoptedIds = new LinkedHashSet<>();

    /** Forgets everything: a new battle deploys afresh. */
    public void reset() {
        heldByOwnerHull.clear();
        leftByOwnerHull.clear();
        spawnedIds.clear();
        skippedIds.clear();
        adoptedIds.clear();
    }

    /**
     * The decision list for one deploy pass.
     *
     * @param ownerId  whose mirror this is; {@code ""} is the anonymous 1:1 slot. Two owners never
     *                 share a count, so one guest's fleet cannot suppress another's.
     * @param roster   the deployable hulls found for that mirror this call, in engine order (they may
     *                 be a subset of the mirror: a hull can be absent from both the reserves and the
     *                 campaign fleet)
     * @param selected the member ids the ship-scope policy chose out of {@code roster}
     * @param present  member ids the engine already holds
     * @return one {@link Decision} per selected hull, in the order the caller should try them
     */
    public List<Decision> plan(String ownerId, List<CoopAllyDeployFilter.Candidate> roster,
                               List<String> selected, Set<String> present) {
        if (selected == null || selected.isEmpty()) {
            return List.of();
        }
        List<CoopAllyDeployFilter.Candidate> effectiveRoster = roster == null ? List.of() : roster;
        Set<String> presentNow = present == null ? Set.of() : present;
        // The wanted count is over the hulls the caller is asking about *now* (the scope's
        // selection), not the whole mirror: a one-ship request that already has its one ship selected
        // must not be able to promote the next hull just because the roster still lists it.
        Map<String, Integer> wanted = countSelectedByHull(effectiveRoster, selected);
        Map<String, Integer> held = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : wanted.entrySet()) {
            Integer already = heldByOwnerHull.get(countKey(ownerId, entry.getKey()));
            if (already != null) {
                held.put(entry.getKey(), already);
            }
        }
        // A hull the engine already holds is this battle's hull, whoever put it there: count it so
        // the rebuilt roster reconciles against the truth instead of the other way round. A hull we
        // spawned ourselves is already counted; adopting it again would double its own count.
        for (String rawId : selected) {
            String memberId = rawId == null ? "" : rawId.trim();
            if (memberId.isEmpty() || !presentNow.contains(memberId)
                    || spawnedIds.contains(memberId)) {
                continue;
            }
            if (!adoptedIds.add(ownerKey(ownerId, memberId))) {
                continue;
            }
            String bucket = bucketOf(hullIdOf(effectiveRoster, memberId));
            held.merge(bucket, 1, Integer::sum);
            heldByOwnerHull.merge(countKey(ownerId, bucket), 1, Integer::sum);
        }
        List<Decision> decisions = new ArrayList<>(selected.size());
        for (String rawId : selected) {
            String memberId = rawId == null ? "" : rawId.trim();
            if (memberId.isEmpty()) {
                continue;
            }
            String hullId = hullIdOf(effectiveRoster, memberId);
            String bucket = bucketOf(hullId);
            Refusal refusal;
            if (presentNow.contains(memberId)) {
                refusal = Refusal.PRESENT;
            } else if (skippedIds.contains(memberId)) {
                refusal = Refusal.SKIPPED;
            } else if (spawnedIds.contains(memberId)) {
                refusal = Refusal.ALREADY_SPAWNED;
            } else if (held.getOrDefault(bucket, 0) >= wanted.getOrDefault(bucket, 0)) {
                // The whole point: the mirror says "one more Hammerhead", this battle already has
                // every Hammerhead the mirror offers, so the hull under its new id is a duplicate.
                refusal = Refusal.HULL_COUNT_MET;
            } else {
                refusal = Refusal.NONE;
            }
            decisions.add(new Decision(memberId, hullId, refusal));
        }
        return List.copyOf(decisions);
    }

    /** Records that {@code decision} was spawned into the engine. */
    public void noteSpawned(String ownerId, Decision decision) {
        if (decision == null || decision.memberId().isEmpty()) {
            return;
        }
        spawnedIds.add(decision.memberId());
        heldByOwnerHull.merge(countKey(ownerId, bucketOf(decision.hullId())), 1, Integer::sum);
    }

    /**
     * Records that one hull is deliberately left in the partner's campaign fleet.
     *
     * @return true when this is a hull the roster genuinely has, i.e. the caller should count it in
     *         its "left N civilian ship(s) at home" line. A rebuilt roster reports the same civilians
     *         under new ids; the per-type count is already met then, so the line is not repeated
     *         every second.
     */
    public boolean noteSkipped(String ownerId, List<CoopAllyDeployFilter.Candidate> roster,
                               String memberId) {
        String id = memberId == null ? "" : memberId.trim();
        if (id.isEmpty() || !skippedIds.add(id)) {
            return false;
        }
        String bucket = bucketOf(hullIdOf(roster, id));
        int total = countByHull(roster, true).getOrDefault(bucket, 0);
        int left = leftByOwnerHull.merge(countKey(ownerId, bucket), 1, Integer::sum);
        return left <= total;
    }

    public boolean hasSpawned(String memberId) {
        return memberId != null && spawnedIds.contains(memberId.trim());
    }

    public boolean isSkipped(String memberId) {
        return memberId != null && skippedIds.contains(memberId.trim());
    }

    /**
     * Takes back "left in the campaign" for one hull: the player asked for it mid-battle, so the
     * counter that refused it must no longer say it was deliberately kept out. The per-hull "left"
     * count is decremented with it, so a later rebuild of the same roster does not report the ship
     * as at home when it is in the engine.
     *
     * @return true when a latch actually held this member, i.e. the caller is releasing a real skip
     */
    public boolean releaseSkipped(String ownerId, String memberId, String hullId) {
        String id = memberId == null ? "" : memberId.trim();
        if (id.isEmpty() || !skippedIds.remove(id)) {
            return false;
        }
        decrement(leftByOwnerHull, countKey(ownerId, bucketOf(hullId)));
        return true;
    }

    /** Every member id this battle has spawned, for callers that ask the old question. */
    public Set<String> spawnedMemberIds() {
        return Set.copyOf(spawnedIds);
    }

    /** How many hulls of {@code hullId} this battle holds for {@code ownerId} (0 when none). */
    public int heldCount(String ownerId, String hullId) {
        Integer count = heldByOwnerHull.get(countKey(ownerId, bucketOf(hullId)));
        return count == null ? 0 : count;
    }

    // ---- pure helpers ----------------------------------------------------------------------------

    /**
     * The hull-class bucket a count is kept under. Deliberately the hull id and never the variant or
     * the member id: a rebuilt mirror may re-fit or re-create the ship, and the count has to mean
     * "one more hull of this type", not "one more instance of this object".
     */
    static String bucketOf(String hullId) {
        return hullId == null ? "" : hullId.trim();
    }

    /** Every deployable hull of the roster, counted per hull id. */
    private static Map<String, Integer> countByHull(List<CoopAllyDeployFilter.Candidate> roster,
                                                   boolean civiliansOnly) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (roster == null) {
            return counts;
        }
        for (CoopAllyDeployFilter.Candidate candidate : roster) {
            if (candidate == null || candidate.memberId().isEmpty()) {
                continue;
            }
            if (civiliansOnly && !candidate.civilian()) {
                continue;
            }
            counts.merge(bucketOf(candidate.hullId()), 1, Integer::sum);
        }
        return counts;
    }

    /** The hulls the caller asked for this pass, counted per hull id. */
    private static Map<String, Integer> countSelectedByHull(
            List<CoopAllyDeployFilter.Candidate> roster, List<String> selected) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (selected == null) {
            return counts;
        }
        for (String rawId : selected) {
            String memberId = rawId == null ? "" : rawId.trim();
            if (memberId.isEmpty()) {
                continue;
            }
            counts.merge(bucketOf(hullIdOf(roster, memberId)), 1, Integer::sum);
        }
        return counts;
    }

    private static String hullIdOf(List<CoopAllyDeployFilter.Candidate> roster, String memberId) {
        if (roster == null) {
            return "";
        }
        for (CoopAllyDeployFilter.Candidate candidate : roster) {
            if (candidate != null && candidate.memberId().equals(memberId)) {
                return candidate.hullId();
            }
        }
        return "";
    }

    private static String countKey(String ownerId, String bucket) {
        return (ownerId == null ? "" : ownerId.trim()) + "\u0000" + bucket;
    }

    /** Reduces one count without leaving a zero behind; a missing key is a no-op. */
    private static void decrement(Map<String, Integer> counts, String key) {
        Integer current = counts.get(key);
        if (current == null) {
            return;
        }
        if (current <= 1) {
            counts.remove(key);
        } else {
            counts.put(key, current - 1);
        }
    }

    private static String ownerKey(String ownerId, String memberId) {
        return (ownerId == null ? "" : ownerId.trim()) + "\u0000" + memberId;
    }
}
