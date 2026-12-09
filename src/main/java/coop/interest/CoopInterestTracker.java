package coop.interest;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Turns a snapshot of player presences into the clusters of players who are currently together.
 *
 * <p>The tracker is the stateful half of the model: {@link CoopInterestRules} knows the thresholds, the
 * tracker remembers which pairs were linked and since when, which is what makes the hysteresis band and
 * the dwell time observable. Every call to {@link #update} is a full snapshot - a pair absent from the
 * snapshot is forgotten, and a player whose cell changed loses all of its links, so leaving a system
 * (or dropping out of hyperspace) cannot leave a stale link behind.
 *
 * <p>Semantics, in the order the code applies them:
 * <ul>
 *   <li>Two players in the same {@link CoopCellKind#SYSTEM} cell are always in one cluster; distance is
 *       never consulted there, matching "a system cell is the system in its entirety".</li>
 *   <li>Two players in the hyperspace cell link when their distance is {@link CoopInterestRules#withinEnter}
 *       ({@code < 3000}) and split only when it is strictly beyond {@link CoopInterestRules#LEAVE_SU}
 *       ({@code > 3600}) <em>and</em> they have been linked for at least
 *       {@link CoopInterestRules#MIN_DWELL_MS}. Between 3000 and 3600 the pair keeps whatever state it
 *       had, which is the flicker guard.</li>
 *   <li>Different cells never link, however close the coordinates read.</li>
 *   <li>Clusters are the connected components of the linked pairs, so they are transitive: A-B and B-C
 *       linked puts A and C in one cluster even when A and C are far apart.</li>
 *   <li>A player with no links is a cluster of one; an id the tracker has never seen has no cluster.</li>
 * </ul>
 *
 * <p>Output is deterministic: components are ordered by their lowest player id and each component is a
 * sorted set, independent of the order the snapshot happened to list its presences in. That matters
 * because the snapshot arrives from the network, where order is not stable between frames.
 *
 * <p>Engine-free: no game API, no threads, no reflection. Not thread-safe; it is a model driven from
 * whatever tick owns the presence stream.
 */
public final class CoopInterestTracker {

    /** Unordered pair key with a canonical order, so (A,B) and (B,A) hit the same state. */
    private record PairKey(String a, String b) {
        static PairKey of(String first, String second) {
            return first.compareTo(second) <= 0
                    ? new PairKey(first, second)
                    : new PairKey(second, first);
        }
    }

    private static final class PairState {
        boolean linked;
        long linkedSinceMs;
    }

    private final Map<String, CoopPlayerPresence> present = new TreeMap<>();
    private final Map<PairKey, PairState> pairs = new HashMap<>();
    private final Map<String, Set<String>> clusterByPlayer = new TreeMap<>();
    private List<Set<String>> lastClusters = List.of();

    /**
     * Consume one full snapshot of presences and return its clusters.
     *
     * @param presences every known player's position at this tick; null or empty means "nobody is
     *                  known", which clears all state.
     * @param nowMs     the snapshot's timestamp, used only for differences (dwell); it is not required
     *                  to be an epoch value and may be any monotonic clock.
     * @return the connected components, each a sorted immutable set, ordered by lowest player id.
     */
    public List<Set<String>> update(List<CoopPlayerPresence> presences, long nowMs) {
        if (presences == null || presences.isEmpty()) {
            reset();
            return List.of();
        }

        // Last occurrence wins for a duplicated id: the snapshot is a per-tick state, and a repeated
        // entry is a producer bug whose second value is the newer one.
        Map<String, CoopPlayerPresence> next = new TreeMap<>();
        for (CoopPlayerPresence presence : presences) {
            if (presence != null) {
                next.put(presence.playerId(), presence);
            }
        }
        if (next.isEmpty()) {
            reset();
            return List.of();
        }

        Set<String> moved = new HashSet<>();
        for (Map.Entry<String, CoopPlayerPresence> entry : next.entrySet()) {
            CoopPlayerPresence before = present.get(entry.getKey());
            if (before == null || !before.cell().equals(entry.getValue().cell())) {
                moved.add(entry.getKey());
            }
        }
        // A pair across cells is meaningless, and a player who changed cell must re-earn its links
        // (including a fresh dwell), so both kinds of state are dropped before re-evaluating.
        pairs.keySet().removeIf(key -> !next.containsKey(key.a())
                || !next.containsKey(key.b())
                || moved.contains(key.a())
                || moved.contains(key.b()));

        present.clear();
        present.putAll(next);

        List<String> ids = new ArrayList<>(next.keySet()); // TreeMap: already sorted
        for (int i = 0; i < ids.size(); i++) {
            for (int j = i + 1; j < ids.size(); j++) {
                evaluate(ids.get(i), ids.get(j), nowMs);
            }
        }

        rebuildClusters(ids);
        return lastClusters;
    }

    /** The cluster the player currently belongs to, or an empty set for an unknown player. */
    public Set<String> clusterOf(String playerId) {
        if (playerId == null) {
            return Set.of();
        }
        return clusterByPlayer.getOrDefault(playerId, Set.of());
    }

    /** True when both players are known and in the same cluster (reflexive: a player shares with itself). */
    public boolean shareCluster(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        Set<String> cluster = clusterByPlayer.get(a);
        return cluster != null && cluster.contains(b);
    }

    /**
     * True when the pair's current state is being held by the hysteresis rules rather than by plain
     * distance: either it is linked although the distance is no longer under
     * {@link CoopInterestRules#ENTER_SU} (a split waiting on the dwell), or it is unlinked although the
     * distance has not yet passed {@link CoopInterestRules#LEAVE_SU}. False for a fresh link, a clean
     * split, a system cell (which has no band) and any unknown pair.
     */
    public boolean hysteresisActive(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        CoopPlayerPresence pa = present.get(a);
        CoopPlayerPresence pb = present.get(b);
        if (pa == null || pb == null || !pa.cell().equals(pb.cell()) || !pa.cell().isHyper()) {
            return false;
        }
        PairState state = pairs.get(PairKey.of(a, b));
        if (state == null) {
            return false;
        }
        float distance = pa.distanceTo(pb);
        return state.linked
                ? !CoopInterestRules.withinEnter(distance)
                : CoopInterestRules.withinLeave(distance);
    }

    /** Forget every player, link and timestamp. The next update starts from a clean slate. */
    public void reset() {
        present.clear();
        pairs.clear();
        clusterByPlayer.clear();
        lastClusters = List.of();
    }

    private void evaluate(String idA, String idB, long nowMs) {
        CoopPlayerPresence a = present.get(idA);
        CoopPlayerPresence b = present.get(idB);
        PairKey key = PairKey.of(idA, idB);
        PairState state = pairs.get(key);

        if (!a.cell().equals(b.cell())) {
            pairs.remove(key);
            return;
        }

        if (!a.cell().isHyper()) {
            // One system, one cell: always together, and the state never depends on a distance.
            if (state == null) {
                state = new PairState();
                state.linkedSinceMs = nowMs;
                pairs.put(key, state);
            }
            state.linked = true;
            return;
        }

        float distance = a.distanceTo(b);
        if (state != null && state.linked) {
            boolean dwellMet = nowMs - state.linkedSinceMs >= CoopInterestRules.MIN_DWELL_MS;
            // The band: inside it nothing changes, whatever the distance did this tick.
            if (CoopInterestRules.withinLeave(distance)) {
                return;
            }
            if (dwellMet) {
                state.linked = false;
            }
            // Beyond LEAVE but still inside the dwell: stay linked and wait; the next tick re-checks.
            return;
        }

        if (CoopInterestRules.withinEnter(distance)) {
            if (state == null) {
                state = new PairState();
                pairs.put(key, state);
            }
            state.linked = true;
            state.linkedSinceMs = nowMs;
        }
        // Otherwise the pair stays unlinked, including anywhere in the 3000..3600 band.
    }

    private void rebuildClusters(List<String> ids) {
        Map<String, String> parent = new HashMap<>();
        for (String id : ids) {
            parent.put(id, id);
        }
        for (Map.Entry<PairKey, PairState> entry : pairs.entrySet()) {
            if (!entry.getValue().linked) {
                continue;
            }
            String rootA = find(parent, entry.getKey().a());
            String rootB = find(parent, entry.getKey().b());
            if (!rootA.equals(rootB)) {
                parent.put(rootB, rootA);
            }
        }

        Map<String, Set<String>> byRoot = new HashMap<>();
        for (String id : ids) {
            byRoot.computeIfAbsent(find(parent, id), root -> new TreeSet<>()).add(id);
        }

        List<Set<String>> components = new ArrayList<>();
        clusterByPlayer.clear();
        for (Set<String> member : byRoot.values()) {
            Set<String> view = Collections.unmodifiableSortedSet(new TreeSet<>(member));
            components.add(view);
            for (String id : member) {
                clusterByPlayer.put(id, view);
            }
        }
        components.sort(Comparator.comparing(component -> component.iterator().next()));
        lastClusters = List.copyOf(components);
    }

    private static String find(Map<String, String> parent, String id) {
        String root = id;
        while (!parent.get(root).equals(root)) {
            root = parent.get(root);
        }
        // Path compression; the sets are tiny and flat, but this keeps repeated lookups cheap.
        String walk = id;
        while (!parent.get(walk).equals(root)) {
            String next = parent.get(walk);
            parent.put(walk, root);
            walk = next;
        }
        return root;
    }
}
