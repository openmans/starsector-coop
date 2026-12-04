package coop.colony;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * R10.3: what changed between two management snapshots of one colony, as the lines a player reads.
 *
 * <p><b>Computed, not shipped.</b> Both engines apply the same absolute {@code COLONY_MGMT} state, so
 * both can derive the same transition from (previous state, new state) and neither needs an event
 * message. That also solves authorship without a new field: the report already says who edited the
 * colony ({@code actingPlayerId}), and the local edit path knows it is the local player.
 *
 * <p><b>The kinds are the roadmap's list, literally.</b> Founding and abandonment live in
 * {@link CoopColonySync}; this class covers the management half — a build starting and finishing, a
 * station upgrading, the industry set changing, an AI core going in or coming out, and a governor
 * being handed over.
 *
 * <p><b>Destructive</b> is the subset R10.6 requires a partner's consent for: an industry removed, an
 * AI core pulled, the colony abandoned (reported by {@link CoopColonyVote.Kind}, not here). A queue
 * entry being cancelled is not on that list — vanilla refunds it, and refusing every accidental
 * "remove from queue" click through a two-player vote would be noise, not safety.
 */
public final class CoopColonyDiff {

    private CoopColonyDiff() {
    }

    /** One difference worth telling a player about. */
    public enum Kind {
        INDUSTRY_ADDED,
        INDUSTRY_REMOVED,
        BUILD_STARTED,
        BUILD_FINISHED,
        UPGRADE_STARTED,
        UPGRADE_FINISHED,
        STATION_UPGRADED,
        AI_CORE_SET,
        AI_CORE_REMOVED,
        SPECIAL_ITEM_SET,
        ADMIN_CHANGED,
        GOVERNOR_CHANGED,
        FREE_PORT_ON,
        FREE_PORT_OFF,
        QUEUE_ADDED,
        QUEUE_REMOVED
    }

    /**
     * One change.
     *
     * @param subject the industry id (or "free port", "queue: mining") the line is about
     * @param detail  the extra clause: the AI core id, the upgrade target, the new governor's name
     */
    public record Change(Kind kind, String subject, String detail) {

        public Change {
            kind = kind == null ? Kind.INDUSTRY_ADDED : kind;
            subject = subject == null ? "" : subject.trim();
            detail = detail == null ? "" : detail.trim();
        }

        /** True when this change is on R10.6's consent list. */
        public boolean destructive() {
            return kind == Kind.INDUSTRY_REMOVED || kind == Kind.AI_CORE_REMOVED;
        }

        /** A short human clause: {@code built Heavy Industry}, {@code AI core alpha_core → none}. */
        public String describe() {
            return switch (kind) {
                case INDUSTRY_ADDED -> "industry added: " + subject;
                case INDUSTRY_REMOVED -> "industry removed: " + subject;
                case BUILD_STARTED -> "construction started: " + subject;
                case BUILD_FINISHED -> "construction finished: " + subject;
                case UPGRADE_STARTED -> "upgrade started: " + subject
                        + (detail.isEmpty() ? "" : " -> " + detail);
                case UPGRADE_FINISHED -> "upgrade finished: " + subject;
                case STATION_UPGRADED -> "station upgraded: " + subject;
                case AI_CORE_SET -> "AI core installed: " + subject
                        + (detail.isEmpty() ? "" : " (" + detail + ")");
                case AI_CORE_REMOVED -> "AI core removed: " + subject;
                case SPECIAL_ITEM_SET -> "special item changed: " + subject;
                case ADMIN_CHANGED -> "administrator changed: " + subject;
                case GOVERNOR_CHANGED -> "governor: " + subject
                        + (detail.isEmpty() ? "" : " (" + detail + ")");
                case FREE_PORT_ON -> "free port opened";
                case FREE_PORT_OFF -> "free port closed";
                case QUEUE_ADDED -> "queued: " + subject;
                case QUEUE_REMOVED -> "removed from queue: " + subject;
            };
        }
    }

    /**
     * Every difference between two snapshots, in a stable order: industries first (in report order),
     * then the queue, then the toggles and people.
     *
     * @param before the last state both engines held; {@code null} means only additions are reported
     * @param after  the new state
     */
    public static List<Change> between(CoopColonyManagement.State before,
                                       CoopColonyManagement.State after) {
        List<Change> changes = new ArrayList<>();
        if (after == null) {
            return changes;
        }
        Map<String, CoopColonyManagement.IndustryState> old = index(before);
        Map<String, CoopColonyManagement.IndustryState> now = index(after);

        // A finished upgrade renames the industry: old id gone, its upgrade target present, and the
        // old record was UPGRADING. That is one transition, not a removal plus an addition.
        Map<String, CoopColonyManagement.IndustryState> renamedByUpgrade = new LinkedHashMap<>();
        for (CoopColonyManagement.IndustryState industry : now.values()) {
            for (CoopColonyManagement.IndustryState previous : old.values()) {
                if (previous.buildState() == CoopColonyManagement.BuildState.UPGRADING
                        && previous.upgradeId().equals(industry.industryId())
                        && !now.containsKey(previous.industryId())) {
                    renamedByUpgrade.put(previous.industryId(), industry);
                }
            }
        }

        for (CoopColonyManagement.IndustryState previous : old.values()) {
            if (!now.containsKey(previous.industryId())) {
                if (renamedByUpgrade.containsKey(previous.industryId())) {
                    CoopColonyManagement.IndustryState target =
                            renamedByUpgrade.get(previous.industryId());
                    if (isStation(target.industryId())) {
                        changes.add(new Change(Kind.STATION_UPGRADED, target.industryId(),
                                previous.industryId()));
                    } else {
                        changes.add(new Change(Kind.UPGRADE_FINISHED, target.industryId(),
                                previous.industryId()));
                    }
                } else {
                    changes.add(new Change(Kind.INDUSTRY_REMOVED, previous.industryId(), ""));
                }
                continue;
            }
            CoopColonyManagement.IndustryState current = now.get(previous.industryId());
            changes.addAll(transition(previous, current));
        }
        for (CoopColonyManagement.IndustryState current : now.values()) {
            if (!old.containsKey(current.industryId()) && !isUpgradeTargetOf(current, old)) {
                changes.add(new Change(Kind.INDUSTRY_ADDED, current.industryId(), ""));
            }
        }

        changes.addAll(queueChanges(before, after));
        if (before != null) {
            if (before.freePort() != after.freePort()) {
                changes.add(new Change(after.freePort() ? Kind.FREE_PORT_ON : Kind.FREE_PORT_OFF,
                        "free port", ""));
            }
            if (!before.admin().equals(after.admin())) {
                changes.add(new Change(Kind.ADMIN_CHANGED, after.admin().kind().name(),
                        after.admin().name()));
            }
            if (!before.governor().equals(after.governor())) {
                changes.add(new Change(Kind.GOVERNOR_CHANGED,
                        after.governor().isAssigned() ? after.governor().displayName() : "none",
                        after.governor().shared() ? "shared" : ""));
            }
        }
        return changes;
    }

    /** True when any change on the list needs the partner's consent (R10.6). */
    public static boolean destructive(List<Change> changes) {
        if (changes == null) {
            return false;
        }
        for (Change change : changes) {
            if (change.destructive()) {
                return true;
            }
        }
        return false;
    }

    /** The first destructive change, or {@code null}: what the consent dialog names. */
    public static Change firstDestructive(List<Change> changes) {
        if (changes == null) {
            return null;
        }
        for (Change change : changes) {
            if (change.destructive()) {
                return change;
            }
        }
        return null;
    }

    /** The one-line summary the feed and the intel record carry. */
    public static String summary(List<Change> changes) {
        if (changes == null || changes.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(changes.size() * 24);
        for (Change change : changes) {
            if (out.length() > 0) {
                out.append("; ");
            }
            out.append(change.describe());
        }
        return out.toString();
    }

    /** Whether an industry id names a station, i.e. this upgrade changes the colony's defence. */
    public static boolean isStation(String industryId) {
        String id = industryId == null ? "" : industryId.toLowerCase(Locale.ROOT);
        return id.startsWith("orbitalstation") || id.startsWith("battlestation")
                || id.startsWith("starfortress");
    }

    private static boolean isUpgradeTargetOf(CoopColonyManagement.IndustryState current,
                                             Map<String, CoopColonyManagement.IndustryState> old) {
        for (CoopColonyManagement.IndustryState previous : old.values()) {
            if (previous.buildState() == CoopColonyManagement.BuildState.UPGRADING
                    && previous.upgradeId().equals(current.industryId())) {
                return true;
            }
        }
        return false;
    }

    private static List<Change> transition(CoopColonyManagement.IndustryState previous,
                                           CoopColonyManagement.IndustryState current) {
        List<Change> changes = new ArrayList<>(2);
        CoopColonyManagement.BuildState from = previous.buildState();
        CoopColonyManagement.BuildState to = current.buildState();
        String id = current.industryId();
        if (from == CoopColonyManagement.BuildState.NONE
                && to == CoopColonyManagement.BuildState.BUILDING) {
            changes.add(new Change(Kind.BUILD_STARTED, id, ""));
        } else if (from == CoopColonyManagement.BuildState.BUILDING
                && to == CoopColonyManagement.BuildState.NONE) {
            changes.add(new Change(Kind.BUILD_FINISHED, id, ""));
        } else if (from == CoopColonyManagement.BuildState.NONE
                && to == CoopColonyManagement.BuildState.UPGRADING) {
            changes.add(new Change(Kind.UPGRADE_STARTED, id, current.upgradeId()));
            if (isStation(current.upgradeId())) {
                changes.add(new Change(Kind.STATION_UPGRADED, current.upgradeId(), ""));
            }
        }
        if (!previous.aiCoreId().equals(current.aiCoreId())) {
            if (current.aiCoreId().isEmpty()) {
                changes.add(new Change(Kind.AI_CORE_REMOVED, id, previous.aiCoreId()));
            } else {
                changes.add(new Change(Kind.AI_CORE_SET, id, current.aiCoreId()));
            }
        }
        if (!previous.specialItemId().equals(current.specialItemId())
                || !previous.specialItemData().equals(current.specialItemData())) {
            changes.add(new Change(Kind.SPECIAL_ITEM_SET, id,
                    current.specialItemId().isEmpty() ? "none" : current.specialItemId()));
        }
        return changes;
    }

    private static List<Change> queueChanges(CoopColonyManagement.State before,
                                             CoopColonyManagement.State after) {
        List<Change> changes = new ArrayList<>();
        List<CoopColonyManagement.QueueItem> oldQueue =
                before == null ? List.of() : before.queue();
        List<CoopColonyManagement.QueueItem> newQueue = after.queue();
        List<String> oldIds = ids(oldQueue);
        List<String> newIds = ids(newQueue);
        for (CoopColonyManagement.QueueItem item : newQueue) {
            if (!oldIds.contains(item.industryId())) {
                changes.add(new Change(Kind.QUEUE_ADDED, item.industryId(),
                        String.valueOf(item.cost())));
            }
        }
        for (CoopColonyManagement.QueueItem item : oldQueue) {
            if (!newIds.contains(item.industryId())) {
                changes.add(new Change(Kind.QUEUE_REMOVED, item.industryId(), ""));
            }
        }
        return changes;
    }

    private static List<String> ids(List<CoopColonyManagement.QueueItem> queue) {
        List<String> ids = new ArrayList<>(queue.size());
        for (CoopColonyManagement.QueueItem item : queue) {
            ids.add(item.industryId());
        }
        return ids;
    }

    private static Map<String, CoopColonyManagement.IndustryState> index(
            CoopColonyManagement.State state) {
        Map<String, CoopColonyManagement.IndustryState> map = new LinkedHashMap<>();
        if (state == null) {
            return map;
        }
        for (CoopColonyManagement.IndustryState industry : state.industries()) {
            map.put(industry.industryId(), industry);
        }
        return map;
    }
}
