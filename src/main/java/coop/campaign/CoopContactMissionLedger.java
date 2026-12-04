package coop.campaign;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static coop.util.CoopText.requireText;

/**
 * The partner's contact-mission journal, as this client stores it: one live record per
 * {@code (owner, mission id)} pair, plus a permanent (session-scoped) reward tally that cannot
 * double-count a mission.
 *
 * <p><b>Not a payment ledger.</b> Nothing here touches the treasury, cargo or reputation. The tally
 * exists so the mirror page can say what the partner earned and so the dedupe is testable in one
 * place: {@link #completedRewardTotal(String)} sums distinct mission ids, so a completion delivered
 * twice — a reliable replay, a host relay to a second guest, a snapshot that repeats it — is
 * counted, and paid, once. Money never moves on this side at all; the owner's own engine already
 * paid it.
 *
 * <p><b>Ordering.</b> {@link CoopContactMission#revision()} is the only ordering authority. An equal
 * or older revision is stale and ignored, which also keeps a snapshot from resurrecting a mission
 * that a later {@code CONTACT_MISSION} already removed. A snapshot removal writes a tombstone at the
 * snapshot's own watermark (not {@code Long.MAX_VALUE}) so a mission that reappears in a reloaded
 * save, with a fresh revision, can still come back.
 *
 * <p><b>Own records are refused.</b> A host relaying a guest's event broadcasts it to every guest,
 * including its origin; the origin sees its own player id and drops it. Keeping that rule here rather
 * than at every call site is what makes the relay safe.
 */
public final class CoopContactMissionLedger {

    /** What one applied record did, so the caller knows which engine action (if any) to take. */
    public enum Outcome {
        ADDED,
        UPDATED,
        REMOVED,
        IGNORED_STALE,
        IGNORED_OWN,
        IGNORED_ABSENT
    }

    public record Change(CoopContactMission mission, Outcome outcome) {
        public Change {
            Objects.requireNonNull(mission, "mission");
            Objects.requireNonNull(outcome, "outcome");
        }

        public boolean touchedEngine() {
            return outcome == Outcome.ADDED || outcome == Outcome.UPDATED || outcome == Outcome.REMOVED;
        }
    }

    /** Live mirrored records, keyed by owner + mission: two seats can mint the same mission id. */
    private final Map<String, CoopContactMission> live = new LinkedHashMap<>();
    /** Highest revision ever accepted per identity, including tombstoned removals. */
    private final Map<String, Long> latestRevision = new LinkedHashMap<>();
    /** identity -> credits, one entry per mission no matter how many completion frames arrive. */
    private final Map<String, Integer> completedCredits = new LinkedHashMap<>();
    /** identity -> owner, kept after the live record is removed so the tally stays attributable. */
    private final Map<String, String> completedOwners = new LinkedHashMap<>();

    private static String identity(String ownerPlayerId, String missionId) {
        return ownerPlayerId + '\u001f' + missionId;
    }

    private static String identity(CoopContactMission record) {
        return identity(record.ownerPlayerId(), record.missionId());
    }

    /**
     * Applies one record. Returns the change to hand to the engine layer; {@code null} is never
     * returned, so a caller can count outcomes without a null check.
     */
    public synchronized Change apply(CoopContactMission record, String localPlayerId) {
        Objects.requireNonNull(record, "record");
        String local = CoopDelimited.normalize(localPlayerId);
        if (!local.isEmpty() && local.equals(record.ownerPlayerId())) {
            return new Change(record, Outcome.IGNORED_OWN);
        }
        String key = identity(record);
        Long seen = latestRevision.get(key);
        if (seen != null && record.revision() <= seen) {
            return new Change(record, Outcome.IGNORED_STALE);
        }
        latestRevision.put(key, record.revision());
        if (record.isGone()) {
            boolean wasLive = live.remove(key) != null;
            return new Change(record, wasLive ? Outcome.REMOVED : Outcome.IGNORED_ABSENT);
        }
        CoopContactMission previous = live.put(key, record);
        if (record.state() == CoopContactMission.State.COMPLETED) {
            completedCredits.merge(key, record.credits(), Math::max);
            completedOwners.putIfAbsent(key, record.ownerPlayerId());
        }
        return new Change(record, previous == null ? Outcome.ADDED : Outcome.UPDATED);
    }

    /**
     * Replaces one owner's subset with a full snapshot.
     *
     * <p>Every record must be owned by {@code ownerPlayerId}; a snapshot that names someone else is
     * rejected as a whole rather than partially applied, because a mixed batch means the sender and
     * receiver disagree about who owns what and guessing would misattribute a mission.
     */
    public synchronized List<Change> applySnapshot(String ownerPlayerId,
                                                   List<CoopContactMission> records,
                                                   String localPlayerId) {
        String owner = requireText(ownerPlayerId, "ownerPlayerId");
        String local = CoopDelimited.normalize(localPlayerId);
        List<CoopContactMission> incoming = records == null ? List.of() : records;
        for (CoopContactMission record : incoming) {
            if (record == null) {
                throw new IllegalArgumentException("snapshot contains a null record");
            }
            if (!owner.equals(record.ownerPlayerId())) {
                throw new IllegalArgumentException("snapshot owner " + owner + " carries a record for "
                        + record.ownerPlayerId());
            }
        }
        if (!local.isEmpty() && local.equals(owner)) {
            return List.of();
        }
        long watermark = 0L;
        List<String> incomingKeys = new ArrayList<>(incoming.size());
        for (CoopContactMission record : incoming) {
            incomingKeys.add(identity(record));
            watermark = Math.max(watermark, record.revision());
            Long seen = latestRevision.get(identity(record));
            if (seen != null) {
                watermark = Math.max(watermark, seen);
            }
        }
        List<Change> changes = new ArrayList<>();
        for (CoopContactMission record : incoming) {
            Change change = apply(record, local);
            if (change.outcome() != Outcome.IGNORED_OWN) {
                changes.add(change);
            }
        }
        // Anything of this owner that the snapshot no longer carries is gone. The tombstone sits at
        // the snapshot watermark, so a reliable replay of an older frame cannot bring it back, while
        // a genuinely new event (a reloaded mission, a fresh revision) still can.
        List<String> vanished = new ArrayList<>();
        for (Map.Entry<String, CoopContactMission> liveEntry : live.entrySet()) {
            CoopContactMission liveMission = liveEntry.getValue();
            if (owner.equals(liveMission.ownerPlayerId())
                    && !incomingKeys.contains(liveEntry.getKey())) {
                vanished.add(liveEntry.getKey());
            }
        }
        for (String key : vanished) {
            CoopContactMission gone = live.remove(key);
            if (gone == null) {
                continue;
            }
            latestRevision.put(key,
                    Math.max(watermark, Math.max(gone.revision(),
                            latestRevision.getOrDefault(key, 0L))));
            changes.add(new Change(gone.withState(CoopContactMission.State.GONE), Outcome.REMOVED));
        }
        return changes;
    }

    /** The live mirrored records, in stable insertion order. */
    public synchronized List<CoopContactMission> mirrored() {
        return new ArrayList<>(live.values());
    }

    /**
     * First mirrored record with this mission id, of any owner. A convenience for callers that hold
     * one mission id; the ledger's real identity is {@code (owner, missionId)}.
     */
    public synchronized CoopContactMission entry(String missionId) {
        String id = requireText(missionId, "missionId");
        for (CoopContactMission record : live.values()) {
            if (record.missionId().equals(id)) {
                return record;
            }
        }
        return null;
    }

    /** Exact lookup when the owner is known. */
    public synchronized CoopContactMission entry(String ownerPlayerId, String missionId) {
        return live.get(identity(requireText(ownerPlayerId, "ownerPlayerId"),
                requireText(missionId, "missionId")));
    }

    public synchronized boolean isEmpty() {
        return live.isEmpty();
    }

    /**
     * Credits from this owner's completed missions, counted once per {@code (owner, mission id)}.
     * A repeated completion, a correction with a bigger reward, or a removal after the fact changes
     * nothing about how many times it is counted.
     */
    public synchronized int completedRewardTotal(String ownerPlayerId) {
        String owner = CoopDelimited.normalize(ownerPlayerId);
        if (owner.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (Map.Entry<String, Integer> counted : completedCredits.entrySet()) {
            if (owner.equals(completedOwners.get(counted.getKey()))) {
                total += counted.getValue();
            }
        }
        return total;
    }

    /** Session teardown. */
    public synchronized void clear() {
        live.clear();
        latestRevision.clear();
        completedCredits.clear();
        completedOwners.clear();
    }
}
