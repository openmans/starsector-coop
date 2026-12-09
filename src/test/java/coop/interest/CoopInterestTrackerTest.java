package coop.interest;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cluster formation over snapshots: whole-system cells are shared unconditionally, hyperspace links
 * use 3000/3600 with a dwell, clusters are transitive, and the result does not depend on the order the
 * snapshot lists its players in.
 */
class CoopInterestTrackerTest {

    private static final long T0 = 1_000_000L;

    private static CoopPlayerPresence inSystem(String id, String system, float x, float y) {
        return new CoopPlayerPresence(id, CoopCell.system(system), x, y);
    }

    private static CoopPlayerPresence inHyper(String id, float x, float y) {
        return new CoopPlayerPresence(id, CoopCell.hyper(), x, y);
    }

    private static Set<String> group(String... ids) {
        return new TreeSet<>(Arrays.asList(ids));
    }

    private static List<Set<String>> snapshot(CoopInterestTracker tracker, long nowMs,
                                              CoopPlayerPresence... presences) {
        return tracker.update(Arrays.asList(presences), nowMs);
    }

    @Test
    void twoPlayersInOneSystemAreTogetherAtAnyDistance() {
        CoopInterestTracker tracker = new CoopInterestTracker();

        List<Set<String>> clusters = snapshot(tracker, T0,
                inSystem("host", "jangala", 0f, 0f),
                inSystem("guest", "jangala", 60_000f, 0f)); // across the whole system

        assertEquals(List.of(group("guest", "host")), clusters);
        assertTrue(tracker.shareCluster("host", "guest"));
        assertTrue(tracker.shareCluster("guest", "host"), "sharing is symmetric");
        assertFalse(tracker.hysteresisActive("host", "guest"), "a system cell has no band");
    }

    @Test
    void aSystemCellIsSharedRegardlessOfHowSmallThePositionsAre() {
        CoopInterestTracker tracker = new CoopInterestTracker();

        assertEquals(List.of(group("a", "b", "c")), snapshot(tracker, T0,
                inSystem("a", "corvus", 0f, 0f),
                inSystem("b", "corvus", 12_000f, -4_000f),
                inSystem("c", "corvus", -9_000f, 7_500f)));
    }

    @Test
    void differentSystemsNeverShareACluster() {
        CoopInterestTracker tracker = new CoopInterestTracker();

        List<Set<String>> clusters = snapshot(tracker, T0,
                inSystem("host", "jangala", 0f, 0f),
                inSystem("guest", "corvus", 10f, 10f)); // coordinates collide on purpose

        assertEquals(List.of(group("guest"), group("host")), clusters);
        assertFalse(tracker.shareCluster("host", "guest"));
        assertFalse(tracker.hysteresisActive("host", "guest"));
    }

    @Test
    void hyperspaceLinksAt2900() {
        CoopInterestTracker tracker = new CoopInterestTracker();

        assertEquals(List.of(group("a", "b")), snapshot(tracker, T0,
                inHyper("a", 0f, 0f),
                inHyper("b", 2900f, 0f)));
        assertTrue(tracker.shareCluster("a", "b"));
        assertFalse(tracker.hysteresisActive("a", "b"), "a fresh link inside 3000 is plain distance, not hysteresis");
    }

    @Test
    void hyperspaceDoesNotLinkFreshAt3100() {
        CoopInterestTracker tracker = new CoopInterestTracker();

        List<Set<String>> clusters = snapshot(tracker, T0,
                inHyper("a", 0f, 0f),
                inHyper("b", 3100f, 0f));

        assertEquals(List.of(group("a"), group("b")), clusters);
        assertFalse(tracker.shareCluster("a", "b"));
    }

    @Test
    void hyperspaceDoesNotLinkAtAllAt3700() {
        CoopInterestTracker tracker = new CoopInterestTracker();

        assertEquals(List.of(group("a"), group("b")), snapshot(tracker, T0,
                inHyper("a", 0f, 0f),
                inHyper("b", 3700f, 0f)));
    }

    @Test
    void exactly3000DoesNotEnterAndExactly3600DoesNotLeave() {
        CoopInterestTracker tracker = new CoopInterestTracker();

        assertEquals(List.of(group("a"), group("b")), snapshot(tracker, T0,
                inHyper("a", 0f, 0f),
                inHyper("b", 3000f, 0f)));

        CoopInterestTracker linked = new CoopInterestTracker();
        snapshot(linked, T0, inHyper("a", 0f, 0f), inHyper("b", 2900f, 0f));
        assertEquals(List.of(group("a", "b")), snapshot(linked, T0 + CoopInterestRules.MIN_DWELL_MS,
                inHyper("a", 0f, 0f),
                inHyper("b", 3600f, 0f)), "3600 is still inside the split radius");
        assertTrue(linked.shareCluster("a", "b"));
    }

    @Test
    void aLinkedPairStaysLinkedInsideTheBand() {
        CoopInterestTracker tracker = new CoopInterestTracker();
        snapshot(tracker, T0, inHyper("a", 0f, 0f), inHyper("b", 2900f, 0f));

        List<Set<String>> clusters = snapshot(tracker, T0 + 500,
                inHyper("a", 0f, 0f),
                inHyper("b", 3100f, 0f));

        assertEquals(List.of(group("a", "b")), clusters);
        assertTrue(tracker.hysteresisActive("a", "b"), "3100 holds the link via hysteresis");
    }

    @Test
    void aDwelledPairSplitsBeyond3700() {
        CoopInterestTracker tracker = new CoopInterestTracker();
        snapshot(tracker, T0, inHyper("a", 0f, 0f), inHyper("b", 2900f, 0f));

        List<Set<String>> clusters = snapshot(tracker, T0 + CoopInterestRules.MIN_DWELL_MS,
                inHyper("a", 0f, 0f),
                inHyper("b", 3700f, 0f));

        assertEquals(List.of(group("a"), group("b")), clusters);
        assertFalse(tracker.shareCluster("a", "b"));
        assertFalse(tracker.hysteresisActive("a", "b"), "3700 after the split is plain distance again");
    }

    @Test
    void theDwellBlocksASplitUntilItExpires() {
        CoopInterestTracker tracker = new CoopInterestTracker();
        snapshot(tracker, T0, inHyper("a", 0f, 0f), inHyper("b", 2900f, 0f));

        assertEquals(List.of(group("a", "b")), snapshot(tracker, T0 + CoopInterestRules.MIN_DWELL_MS - 1,
                inHyper("a", 0f, 0f),
                inHyper("b", 3700f, 0f)), "one millisecond short of the dwell, the pair must hold");
        assertTrue(tracker.hysteresisActive("a", "b"), "the link is being held by the dwell, not by distance");

        assertEquals(List.of(group("a"), group("b")), snapshot(tracker, T0 + CoopInterestRules.MIN_DWELL_MS,
                inHyper("a", 0f, 0f),
                inHyper("b", 3700f, 0f)));
    }

    @Test
    void aPairThatSplitInsideTheBandDoesNotFlickerBackIn() {
        CoopInterestTracker tracker = new CoopInterestTracker();
        // Linked, then splits once the dwell is over.
        snapshot(tracker, T0, inHyper("a", 0f, 0f), inHyper("b", 2900f, 0f));
        snapshot(tracker, T0 + CoopInterestRules.MIN_DWELL_MS, inHyper("a", 0f, 0f), inHyper("b", 3700f, 0f));

        // And then hovers in the band for a while: 3050 / 3550 alternating, nothing may link again.
        for (int i = 0; i < 40; i++) {
            float x = (i % 2 == 0) ? 3050f : 3550f;
            List<Set<String>> clusters = snapshot(tracker, T0 + CoopInterestRules.MIN_DWELL_MS + 100L * (i + 1),
                    inHyper("a", 0f, 0f),
                    inHyper("b", x, 0f));
            assertEquals(List.of(group("a"), group("b")), clusters, "flicker at sample " + i + " (x=" + x + ")");
        }
        assertTrue(tracker.hysteresisActive("a", "b"), "unlinked inside the band is hysteresis too");
    }

    @Test
    void aLinkedPairHoveringAtTheBoundaryNeverFlickersOut() {
        CoopInterestTracker tracker = new CoopInterestTracker();
        snapshot(tracker, T0, inHyper("a", 0f, 0f), inHyper("b", 2900f, 0f));

        for (int i = 0; i < 60; i++) {
            float x = (i % 3 == 0) ? 3000f : (i % 3 == 1 ? 3400f : 3599f);
            long now = T0 + 100L * (i + 1);
            List<Set<String>> clusters = snapshot(tracker, now, inHyper("a", 0f, 0f), inHyper("b", x, 0f));
            assertEquals(List.of(group("a", "b")), clusters, "flicker at sample " + i + " (x=" + x + ")");
        }
    }

    @Test
    void aFleetJumpingOutAndBackWithinTheDwellDoesNotSplitThePair() {
        CoopInterestTracker tracker = new CoopInterestTracker();
        snapshot(tracker, T0, inHyper("a", 0f, 0f), inHyper("b", 2900f, 0f));

        assertEquals(List.of(group("a", "b")), snapshot(tracker, T0 + 600,
                inHyper("a", 0f, 0f),
                inHyper("b", 9000f, 0f)), "a burn snapshot cannot split a pair younger than the dwell");

        assertEquals(List.of(group("a", "b")), snapshot(tracker, T0 + 1200,
                inHyper("a", 0f, 0f),
                inHyper("b", 2500f, 0f)));
    }

    @Test
    void clustersAreTransitive() {
        CoopInterestTracker tracker = new CoopInterestTracker();

        // A~B 2900, B~C 2900, A-C 5800: all three are one cluster through B.
        List<Set<String>> clusters = snapshot(tracker, T0,
                inHyper("a", 0f, 0f),
                inHyper("b", 2900f, 0f),
                inHyper("c", 5800f, 0f));

        assertEquals(List.of(group("a", "b", "c")), clusters);
        assertTrue(tracker.shareCluster("a", "c"));
        assertEquals(group("a", "b", "c"), tracker.clusterOf("c"));
    }

    @Test
    void clustersMergeAndSplitAcrossUpdates() {
        CoopInterestTracker tracker = new CoopInterestTracker();

        assertEquals(List.of(group("a", "b"), group("c")), snapshot(tracker, T0,
                inHyper("a", 0f, 0f),
                inHyper("b", 2900f, 0f),
                inHyper("c", 8000f, 0f))); // 5100 from b: a separate cluster for now

        assertEquals(List.of(group("a", "b", "c")), snapshot(tracker, T0 + 100,
                inHyper("a", 0f, 0f),
                inHyper("b", 2900f, 0f),
                inHyper("c", 5600f, 0f)), "c closed on b, so it joins b's cluster");
    }

    @Test
    void aSystemAndHyperspaceNeverSharingACellMeansNoLink() {
        CoopInterestTracker tracker = new CoopInterestTracker();

        assertEquals(List.of(group("a"), group("b")), snapshot(tracker, T0,
                inSystem("a", "jangala", 0f, 0f),
                inHyper("b", 0f, 0f)), "identical coordinates in different cells are not together");
    }

    @Test
    void aChangeOfCellResetsTheLinksAndTheDwell() {
        CoopInterestTracker tracker = new CoopInterestTracker();
        snapshot(tracker, T0, inHyper("a", 0f, 0f), inHyper("b", 2900f, 0f));
        assertTrue(tracker.shareCluster("a", "b"));

        assertEquals(List.of(group("a"), group("b")), snapshot(tracker, T0 + 500,
                inSystem("a", "jangala", 0f, 0f),
                inHyper("b", 2900f, 0f)), "leaving hyperspace drops the link immediately");

        assertEquals(List.of(group("a", "b")), snapshot(tracker, T0 + 1000,
                inHyper("a", 0f, 0f),
                inHyper("b", 2900f, 0f)), "back in hyperspace, the pair links again");

        assertEquals(List.of(group("a", "b")), snapshot(tracker, T0 + 1500,
                inHyper("a", 0f, 0f),
                inHyper("b", 3700f, 0f)), "the dwell restarted at the re-link, so the split must wait");
        assertEquals(List.of(group("a"), group("b")), snapshot(tracker, T0 + 1000 + CoopInterestRules.MIN_DWELL_MS,
                inHyper("a", 0f, 0f),
                inHyper("b", 3700f, 0f)));
    }

    @Test
    void aPlayerMissingFromTheSnapshotIsForgotten() {
        CoopInterestTracker tracker = new CoopInterestTracker();
        snapshot(tracker, T0, inHyper("a", 0f, 0f), inHyper("b", 2900f, 0f));

        assertEquals(List.of(group("a")), snapshot(tracker, T0 + 100, inHyper("a", 0f, 0f)));
        assertEquals(Set.of(), tracker.clusterOf("b"));
        assertFalse(tracker.shareCluster("a", "b"));

        assertEquals(List.of(group("a", "b")), snapshot(tracker, T0 + 200,
                inHyper("a", 0f, 0f),
                inHyper("b", 2900f, 0f)), "a returning pair links fresh");
    }

    @Test
    void onePlayerIsAClusterOfOneAndAnUnknownIdHasNoCluster() {
        CoopInterestTracker tracker = new CoopInterestTracker();

        assertEquals(List.of(group("solo")), snapshot(tracker, T0, inHyper("solo", 100f, 100f)));
        assertEquals(group("solo"), tracker.clusterOf("solo"));
        assertTrue(tracker.shareCluster("solo", "solo"));
        assertEquals(Set.of(), tracker.clusterOf("nobody"));
        assertFalse(tracker.shareCluster("solo", "nobody"));
        assertFalse(tracker.shareCluster("nobody", "solo"));
        assertFalse(tracker.hysteresisActive("solo", "nobody"));
        assertEquals(Set.of(), tracker.clusterOf(null));
    }

    @Test
    void emptyInputsProduceNoClustersAndClearState() {
        CoopInterestTracker tracker = new CoopInterestTracker();
        snapshot(tracker, T0, inHyper("a", 0f, 0f), inHyper("b", 2900f, 0f));

        assertEquals(List.of(), tracker.update(List.of(), T0 + 10));
        assertEquals(Set.of(), tracker.clusterOf("a"));
        assertEquals(List.of(), tracker.update(null, T0 + 20));

        assertEquals(List.of(group("a", "b")), snapshot(tracker, T0 + 30,
                inHyper("a", 0f, 0f),
                inHyper("b", 2900f, 0f)), "the tracker is usable again after an empty snapshot");
    }

    @Test
    void resetForgetsEverythingIncludingTheDwell() {
        CoopInterestTracker tracker = new CoopInterestTracker();
        snapshot(tracker, T0, inHyper("a", 0f, 0f), inHyper("b", 2900f, 0f));

        tracker.reset();

        assertEquals(Set.of(), tracker.clusterOf("a"));
        assertFalse(tracker.shareCluster("a", "b"));
        assertFalse(tracker.hysteresisActive("a", "b"));

        // Freshly re-linked, so the dwell starts over: beyond LEAVE right away must not split.
        assertEquals(List.of(group("a", "b")), snapshot(tracker, T0 + 10,
                inHyper("a", 0f, 0f),
                inHyper("b", 2900f, 0f)));
        assertEquals(List.of(group("a", "b")), snapshot(tracker, T0 + 500,
                inHyper("a", 0f, 0f),
                inHyper("b", 3700f, 0f)));
    }

    @Test
    void duplicatePlayerIdsResolveToTheLastEntry() {
        CoopInterestTracker tracker = new CoopInterestTracker();

        List<Set<String>> clusters = tracker.update(Arrays.asList(
                inHyper("a", 0f, 0f),
                inHyper("b", 2900f, 0f),
                inHyper("b", 6000f, 0f)), T0);

        assertEquals(List.of(group("a"), group("b")), clusters);
    }

    @Test
    void theResultIsIndependentOfTheSnapshotOrder() {
        List<CoopPlayerPresence> forward = List.of(
                inHyper("a", 0f, 0f),
                inHyper("b", 2900f, 0f),
                inHyper("c", 5800f, 0f),
                inHyper("d", 20_000f, 0f),
                inHyper("e", 20_500f, 0f));
        List<CoopPlayerPresence> backward = new ArrayList<>(forward);
        Collections.reverse(backward);
        List<CoopPlayerPresence> rotated = new ArrayList<>(forward);
        Collections.rotate(rotated, 2);

        CoopInterestTracker first = new CoopInterestTracker();
        List<Set<String>> expected = first.update(forward, T0);
        assertEquals(List.of(group("a", "b", "c"), group("d", "e")), expected);

        assertEquals(expected, new CoopInterestTracker().update(backward, T0));
        assertEquals(expected, new CoopInterestTracker().update(rotated, T0));

        // And the tracker's own state stays deterministic across shuffled repeats.
        assertEquals(first.update(backward, T0 + 100), first.update(rotated, T0 + 100));
    }

    @Test
    void theReturnedClustersAreSortedAndUnmodifiable() {
        CoopInterestTracker tracker = new CoopInterestTracker();

        List<Set<String>> clusters = snapshot(tracker, T0,
                inHyper("zeta", 20_000f, 0f),
                inHyper("alpha", 0f, 0f),
                inHyper("mike", 2900f, 0f));

        assertEquals(List.of(group("alpha", "mike"), group("zeta")), clusters);
        List<String> firstComponent = new ArrayList<>(clusters.get(0));
        assertEquals(List.of("alpha", "mike"), firstComponent, "members iterate in sorted order");
        assertThrows(UnsupportedOperationException.class, () -> clusters.get(0).add("intruder"));
    }
}
