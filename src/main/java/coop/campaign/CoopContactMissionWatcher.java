package coop.campaign;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.comm.IntelManagerAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.impl.campaign.intel.contacts.ContactIntel;
import com.fs.starfarer.api.impl.campaign.missions.hub.BaseHubMission;
import com.fs.starfarer.api.impl.campaign.missions.hub.BaseHubMission.HubMissionResult;

import coop.util.CoopLog;

/**
 * Watches the local engine's accepted contact missions and turns every visible change into one
 * {@link CoopContactMission} event for the partner.
 *
 * <h2>Why polling, not a listener</h2>
 *
 * <p>Vanilla exposes no "contact mission accepted" or "mission ended" callback. What it does expose
 * is the intel manager: an accepted hub mission <em>is</em> an intel entry
 * ({@code BaseHubMission extends BaseIntelPlugin}), and its own public API carries the facts a
 * partner needs — {@code getMissionId()}, {@code getPerson()}, {@code getResult()} (success, credits,
 * xp), {@code getCreditsReward()}, {@code getXPReward()} and the stage text. So the watcher walks
 * {@code getIntel(BaseHubMission.class)} on a one-second cadence and diffs what it sees. Nothing here
 * reconstructs a mission: only identity and the visible result cross the wire.
 *
 * <h2>What counts as a contact mission</h2>
 *
 * <ul>
 *   <li><b>Not a bar offer.</b> {@code isBarEvent()} is true for the missions a portside bar event
 *   produced; those already have their own replication path (the Phase 12c bar pool and its
 *   first-come claims), and folding them in here would show the same mission twice.</li>
 *   <li><b>Has a giver person.</b> A contact mission always names the contact it came from. A
 *   story/rulecmd mission without a person is not a contact's job and is skipped rather than
 *   mislabelled.</li>
 *   <li><b>Visible.</b> Hidden intel is not in the owner's Intel screen, so mirroring it would show
 *   the partner something the owner cannot see.</li>
 * </ul>
 *
 * <h2>Deadline</h2>
 *
 * <p>{@code BaseHubMission} keeps its time limit in a protected {@code timeLimit} field and its
 * running time in a protected {@code elapsed} field, with no public getters. Both are read through
 * {@link MethodHandles} (never {@code java.lang.reflect}, which the script classloader blocks), the
 * same escape hatch {@link CoopBarSync} uses for the bar seed. Every access is defensive: a failed
 * lookup yields {@link CoopContactMission#UNKNOWN_DEADLINE} and the mirror omits the line rather than
 * inventing a number. {@code timeLimit.days} itself is public once the field is reached.
 */
public final class CoopContactMissionWatcher {

    /** How long the mirror records are considered valid without a fresh read. */
    static final int STAGE_TEXT_LIMIT = 600;

    /**
     * The diff seam, so appeared / changed / disappeared is unit-tested without an engine.
     * {@link EngineProbe} is the live implementation.
     */
    public interface Probe {
        /**
         * The owner's currently accepted contact missions, or {@code null} when the intel manager
         * could not be read. Null must never be read as "all missions are gone".
         */
        List<CoopContactMission> snapshot(String ownerPlayerId);
    }

    private final Probe probe;
    private final LongSupplier clock;
    private final Map<String, CoopContactMission> lastById = new LinkedHashMap<>();
    private long lastRevision;

    public CoopContactMissionWatcher() {
        this(new EngineProbe(), System::currentTimeMillis);
    }

    /** Test seam. */
    CoopContactMissionWatcher(Probe probe, LongSupplier clock) {
        this.probe = probe;
        this.clock = clock;
    }

    /** Session (re)start: forget the baseline; the next poll only establishes one. */
    public void reset() {
        lastById.clear();
        lastRevision = 0L;
    }

    /**
     * Sends nothing, but adopts {@code current} as the baseline. Called right after a
     * {@code CONTACT_SYNC} so the very next poll does not re-emit every mission the snapshot just
     * described as a fresh event.
     */
    public void adoptBaseline(List<CoopContactMission> current) {
        lastById.clear();
        if (current == null) {
            return;
        }
        for (CoopContactMission record : current) {
            lastById.put(record.missionId(), record);
        }
    }

    /**
     * One poll: the events the partner has not seen yet, each carrying a fresh revision.
     *
     * <p>Order is deliberate: changes to missions that still exist come first, removals last, so a
     * snapshot of the same tick applied by the receiver cannot resurrect a mission in between.
     */
    public List<CoopContactMission> poll(String ownerPlayerId) {
        if (ownerPlayerId == null || ownerPlayerId.trim().isEmpty()) {
            return List.of();
        }
        List<CoopContactMission> current = probe.snapshot(ownerPlayerId.trim());
        if (current == null) {
            // "I could not look" is not "everything is gone": keep the baseline and try again.
            return List.of();
        }
        Map<String, CoopContactMission> currentById = new LinkedHashMap<>();
        for (CoopContactMission record : current) {
            if (record != null) {
                currentById.putIfAbsent(record.missionId(), record);
            }
        }
        List<CoopContactMission> events = new ArrayList<>();
        for (CoopContactMission record : currentById.values()) {
            CoopContactMission previous = lastById.get(record.missionId());
            if (previous == null || !previous.sameContent(record)) {
                events.add(record.withRevision(nextRevision()));
            }
        }
        for (CoopContactMission previous : lastById.values()) {
            if (!currentById.containsKey(previous.missionId())) {
                events.add(previous.withState(CoopContactMission.State.GONE)
                        .withRevision(nextRevision()));
            }
        }
        lastById.clear();
        lastById.putAll(currentById);
        return events;
    }

    /**
     * The current list without diffing or minting anything, for the {@code CONTACT_SYNC} baseline a
     * session start sends. Returns {@code null} when the engine cannot be read: a snapshot is a
     * full statement, so "unreadable" and "nothing" must not be conflated — an empty snapshot would
     * tell the partner to drop every mission of ours.
     */
    public List<CoopContactMission> capture(String ownerPlayerId) {
        if (ownerPlayerId == null || ownerPlayerId.trim().isEmpty()) {
            return null;
        }
        return probe.snapshot(ownerPlayerId.trim());
    }

    /**
     * The same capture with a fresh revision on every record, for a snapshot that must supersede
     * what the partner stored last session. {@code null} when unreadable, as for {@link #capture}.
     */
    public List<CoopContactMission> captureStamped(String ownerPlayerId) {
        List<CoopContactMission> current = capture(ownerPlayerId);
        if (current == null) {
            return null;
        }
        List<CoopContactMission> stamped = new ArrayList<>(current.size());
        for (CoopContactMission record : current) {
            stamped.add(record.withRevision(nextRevision()));
        }
        return stamped;
    }

    /** Monotonic across events and across sessions, so a replayed frame can never look newer. */
    private long nextRevision() {
        long candidate = Math.max(clock.getAsLong(), lastRevision + 1L);
        lastRevision = candidate;
        return candidate;
    }

    /**
     * The mission ids this side currently holds, or an empty set when the engine cannot be read.
     *
     * <p>Used by the host for one specific reality of this mod: a guest loads the host's shared save,
     * so the guest's intel manager starts out holding <em>the host's own</em> mission intels under
     * the guest's player id. Without a filter the host would mirror its own mission twice (once from
     * its own watcher, once from the guest's snapshot). Mission ids are random and unique, so an id
     * the host already holds in a guest frame is that shared-save copy, never a coincidence.
     */
    public Set<String> currentMissionIds(String ownerPlayerId) {
        List<CoopContactMission> current = capture(ownerPlayerId);
        if (current == null || current.isEmpty()) {
            return Set.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (CoopContactMission record : current) {
            ids.add(record.missionId());
        }
        return ids;
    }

    /**
     * Drops records whose mission id is already held locally. Pure so the shared-save rule is tested
     * without an engine; the host applies it to every guest frame before mirroring it.
     */
    public static List<CoopContactMission> excludingMissionIds(List<CoopContactMission> records,
                                                               Set<String> heldIds) {
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        if (heldIds == null || heldIds.isEmpty()) {
            return records;
        }
        List<CoopContactMission> kept = new ArrayList<>(records.size());
        for (CoopContactMission record : records) {
            if (record != null && !heldIds.contains(record.missionId())) {
                kept.add(record);
            }
        }
        return kept;
    }

    // ---- Engine wiring -------------------------------------------------------------------------

    /** {@link Probe} over the live intel manager. */
    static final class EngineProbe implements Probe {
        /**
         * {@code timeLimit} and {@code elapsed} on {@code BaseHubMission}; resolved once, lazily,
         * because a campaign that never accepts a contact mission should never touch them.
         */
        private static MethodHandle timeLimitGetter;
        private static MethodHandle elapsedGetter;
        private static boolean handlesResolved;
        private static boolean handlesFailed;

        @Override
        public List<CoopContactMission> snapshot(String ownerPlayerId) {
            try {
                SectorAPI sector = Global.getSector();
                if (sector == null) {
                    return null;
                }
                IntelManagerAPI intel = sector.getIntelManager();
                if (intel == null) {
                    return null;
                }
                List<IntelInfoPlugin> items = intel.getIntel(BaseHubMission.class);
                if (items == null) {
                    return null;
                }
                Map<String, String> contactStates = contactStates(intel);
                List<CoopContactMission> records = new ArrayList<>();
                for (IntelInfoPlugin item : new ArrayList<>(items)) {
                    CoopContactMission record = captureOne(item, ownerPlayerId, contactStates);
                    if (record != null) {
                        records.add(record);
                    }
                }
                return records;
            } catch (RuntimeException | LinkageError ex) {
                CoopLog.warn(CoopContactMissionWatcher.class,
                        "Failed to read accepted contact missions; the mirror will retry", ex);
                return null;
            }
        }

        /**
         * Person id -> contact state name, read once per snapshot. {@code ContactIntel.getContactIntel}
         * walks the whole contact list per call, so resolving it per mission would be quadratic in a
         * late campaign.
         */
        private Map<String, String> contactStates(IntelManagerAPI intel) {
            Map<String, String> states = new LinkedHashMap<>();
            try {
                List<IntelInfoPlugin> contacts = intel.getIntel(ContactIntel.class);
                if (contacts == null) {
                    return states;
                }
                for (IntelInfoPlugin item : contacts) {
                    if (item instanceof ContactIntel contact) {
                        PersonAPI person = contact.getPerson();
                        if (person != null && person.getId() != null && contact.getState() != null) {
                            states.putIfAbsent(person.getId(), contact.getState().name());
                        }
                    }
                }
            } catch (RuntimeException | LinkageError ex) {
                CoopLog.debug(CoopContactMissionWatcher.class,
                        "Contact roster unreadable; contact availability will be blank: " + ex);
            }
            return states;
        }

        private CoopContactMission captureOne(IntelInfoPlugin item, String ownerPlayerId,
                                              Map<String, String> contactStates) {
            if (!(item instanceof BaseHubMission mission)) {
                return null;
            }
            try {
                if (mission.isBarEvent() || mission.isHidden()) {
                    return null;
                }
                String missionId = mission.getMissionId();
                if (missionId == null || missionId.trim().isEmpty()) {
                    return null;
                }
                PersonAPI person = mission.getPerson();
                if (person == null) {
                    // No giver: a story or rulecmd mission, not a contact's job.
                    return null;
                }
                HubMissionResult result = mission.getResult();
                CoopContactMission.State state;
                int credits;
                int xp;
                if (result == null) {
                    state = CoopContactMission.State.ACCEPTED;
                    credits = mission.getCreditsReward();
                    xp = mission.getXPReward();
                } else {
                    state = result.success
                            ? CoopContactMission.State.COMPLETED
                            : CoopContactMission.State.FAILED;
                    credits = result.reward;
                    xp = result.xp;
                }
                String contactId = person.getId() == null ? "" : person.getId();
                String contactName = person.getNameString() == null ? "" : person.getNameString();
                String factionId = person.getFaction() == null || person.getFaction().getId() == null
                        ? "" : person.getFaction().getId();
                String marketId = person.getMarket() == null || person.getMarket().getId() == null
                        ? "" : person.getMarket().getId();
                String contactState = contactStates.getOrDefault(contactId, "");
                String title = titleOf(mission);
                return new CoopContactMission(missionId, ownerPlayerId, "",
                        contactId, contactName, factionId, contactState, marketId, title, state,
                        credits, xp, deadlineDays(mission), 1L, stageText(mission));
            } catch (RuntimeException | LinkageError ex) {
                // One unreadable mission must not hide the rest. This is a debug line, not a warn:
                // a modded mission class throwing here would otherwise log once a second.
                CoopLog.debug(CoopContactMissionWatcher.class,
                        "Skipping unreadable contact mission: " + ex);
                return null;
            }
        }

        private static String titleOf(BaseHubMission mission) {
            String name = mission.getName();
            if (name == null || name.trim().isEmpty()) {
                name = mission.getBaseName();
            }
            return name == null || name.trim().isEmpty() ? "Contact mission" : name.trim();
        }

        private static String stageText(BaseHubMission mission) {
            String text = mission.getStageDescriptionText();
            if (text == null || text.trim().isEmpty()) {
                text = mission.getNextStepText();
            }
            if (text == null) {
                return "";
            }
            String trimmed = text.trim();
            return trimmed.length() <= STAGE_TEXT_LIMIT ? trimmed
                    : trimmed.substring(0, STAGE_TEXT_LIMIT);
        }

        /**
         * Remaining days from the mission's own time limit, or {@link
         * CoopContactMission#UNKNOWN_DEADLINE}. Best effort by design: a vanilla build that renames
         * the fields degrades the deadline line to "unknown", never the whole mirror.
         */
        private static long deadlineDays(BaseHubMission mission) {
            try {
                if (!resolveDeadlineHandles()) {
                    return CoopContactMission.UNKNOWN_DEADLINE;
                }
                Object limit = timeLimitGetter.invoke(mission);
                if (!(limit instanceof BaseHubMission.TimeLimitData data) || data.days <= 0f) {
                    return CoopContactMission.UNKNOWN_DEADLINE;
                }
                float elapsed = (float) elapsedGetter.invoke(mission);
                float remaining = data.days - Math.max(0f, elapsed);
                return remaining <= 0f ? 0L : (long) Math.ceil(remaining);
            } catch (Throwable t) {
                CoopLog.debug(CoopContactMissionWatcher.class,
                        "Contact mission deadline unreadable; reporting unknown: " + t);
                return CoopContactMission.UNKNOWN_DEADLINE;
            }
        }

        private static synchronized boolean resolveDeadlineHandles() {
            if (handlesResolved) {
                return !handlesFailed;
            }
            handlesResolved = true;
            try {
                MethodHandles.Lookup priv = MethodHandles.privateLookupIn(
                        BaseHubMission.class, MethodHandles.lookup());
                timeLimitGetter = priv.findGetter(BaseHubMission.class, "timeLimit",
                        BaseHubMission.TimeLimitData.class);
                elapsedGetter = priv.findGetter(BaseHubMission.class, "elapsed", float.class);
                return true;
            } catch (RuntimeException | LinkageError | IllegalAccessException | NoSuchFieldException ex) {
                handlesFailed = true;
                CoopLog.warn(CoopContactMissionWatcher.class,
                        "Contact mission deadline fields are not reachable; the mirror will say"
                                + " \"unknown\" instead of a countdown", ex);
                return false;
            }
        }
    }
}
