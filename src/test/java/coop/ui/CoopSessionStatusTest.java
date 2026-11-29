package coop.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The session-health row's wording, thresholds and collapse rule. All pure: {@link CoopSessionStatus}
 * formats a record that the pump fills from state it already owns, so nothing here needs a socket, a
 * sector or a renderer — which is the whole reason the formatter was split out of the HUD.
 */
class CoopSessionStatusTest {

    private static final String DOT = CoopHudState.SEPARATOR_DOT;
    private static final String PIPE = CoopHudState.SEPARATOR_PIPE;

    /** The ordinary case: a two-player session, UDP, default cadence, nothing dropped. */
    private static CoopSessionStatus healthy(Integer rttMillis, int jitterMillis) {
        return new CoopSessionStatus(true, rttMillis, jitterMillis, 0, false,
                CoopHudState.DEFAULT_CADENCE_HZ, 0, CoopSessionStatus.DEFAULT_PLAYERS);
    }

    @Test
    void noSessionDrawsNoRowAtAll() {
        assertEquals("", CoopSessionStatus.format(CoopSessionStatus.inactive()));
        assertEquals("", CoopSessionStatus.format(CoopSessionStatus.inactive(), PIPE));
        assertEquals("", CoopSessionStatus.format(null));
        assertFalse(CoopSessionStatus.inactive().healthy());
    }

    @Test
    void aHealthyLinkCollapsesToTheShapeTheRoadmapAskedFor() {
        assertEquals("COOP" + DOT + "24 ms" + DOT + "2 ms" + DOT + "ok",
                CoopSessionStatus.format(healthy(24, 2)));
    }

    @Test
    void theCollapsedRowNamesNothingThatIsNormal() {
        String line = CoopSessionStatus.format(healthy(24, 2));

        assertFalse(line.contains("loss"), "0% loss is not a fact worth a segment: " + line);
        assertFalse(line.contains("udp"), "UDP is the normal transport: " + line);
        assertFalse(line.contains("players"), "two players is the standard pair: " + line);
        assertFalse(line.contains("Hz"), "the default cadence is the norm: " + line);
        assertTrue(line.endsWith(CoopSessionStatus.VERDICT_OK), line);
    }

    @Test
    void theFontSafePipeSeparatorIsHonoured() {
        assertEquals("COOP | 24 ms | 2 ms | ok", CoopSessionStatus.format(healthy(24, 2), PIPE));
    }

    @Test
    void aNullOrBlankSeparatorFallsBackToThePipe() {
        assertEquals("COOP | 24 ms | 2 ms | ok", CoopSessionStatus.format(healthy(24, 2), null));
        assertEquals("COOP | 24 ms | 2 ms | ok", CoopSessionStatus.format(healthy(24, 2), ""));
    }

    @Test
    void anUnmeasuredPingSaysSoInsteadOfShowingAFakeZero() {
        assertEquals("COOP" + DOT + "ping --" + DOT + "0 ms" + DOT + "ok",
                CoopSessionStatus.format(healthy(null, 0)));
    }

    @Test
    void anyLossExpandsTheRowAndWarns() {
        CoopSessionStatus status = new CoopSessionStatus(true, 24, 3, 4, false, 10, 0, 2);

        assertEquals("COOP" + DOT + "24 ms" + DOT + "3 ms" + DOT + "loss 4%" + DOT + "warn",
                CoopSessionStatus.format(status));
        assertTrue(status.warn());
        assertFalse(status.degraded());
        assertFalse(status.healthy());
    }

    @Test
    void lossAtTheDoctorThresholdIsDegraded() {
        CoopSessionStatus status = new CoopSessionStatus(true, 24, 3,
                CoopSessionStatus.DEGRADED_LOSS_PERCENT, false, 10, 0, 2);

        assertTrue(status.degraded());
        assertFalse(status.warn(), "degraded is the stronger verdict, not an extra flag");
        assertTrue(CoopSessionStatus.format(status).endsWith(CoopSessionStatus.VERDICT_DEGRADED));
    }

    @Test
    void slowRttIsDegradedAtTheSameThresholdTheDoctorUses() {
        CoopSessionStatus at = new CoopSessionStatus(true, CoopSessionStatus.DEGRADED_RTT_MILLIS,
                10, 0, false, 10, 0, 2);
        CoopSessionStatus below = new CoopSessionStatus(true,
                CoopSessionStatus.DEGRADED_RTT_MILLIS - 1, 10, 0, false, 10, 0, 2);

        assertTrue(at.degraded());
        assertFalse(below.degraded(), "399 ms is slow but not degraded");
        assertTrue(CoopSessionStatus.format(at).endsWith(CoopSessionStatus.VERDICT_DEGRADED));
    }

    @Test
    void theTcpFallbackIsNamedAndWarns() {
        CoopSessionStatus status = new CoopSessionStatus(true, 24, 2, 0, true, 10, 0, 2);

        assertEquals("COOP" + DOT + "24 ms" + DOT + "2 ms" + DOT + "tcp fallback" + DOT + "warn",
                CoopSessionStatus.format(status));
        assertTrue(status.warn());
    }

    @Test
    void droppedCombatMessagesAreNamedAndWarn() {
        CoopSessionStatus status = new CoopSessionStatus(true, 24, 2, 0, false, 10, 12, 2);

        assertTrue(CoopSessionStatus.format(status).contains("drop 12"));
        assertTrue(status.warn());
    }

    @Test
    void theFloorCadenceTierIsNamedAndWarnsWhileTheDefaultIsSilent() {
        CoopSessionStatus floor = new CoopSessionStatus(true, 24, 2, 0, false, 5, 0, 2);
        CoopSessionStatus normal = healthy(24, 2);

        assertTrue(CoopSessionStatus.format(floor).contains("5 Hz"));
        assertTrue(floor.warn());
        assertFalse(CoopSessionStatus.format(normal).contains("Hz"));
        assertFalse(normal.warn());
    }

    @Test
    void thePartySizeIsShownOnlyWhenItIsNotTheStandardPair() {
        CoopSessionStatus three = new CoopSessionStatus(true, 24, 2, 0, false, 10, 0, 3);
        CoopSessionStatus emptyTable = new CoopSessionStatus(true, 24, 2, 0, false, 10, 0, 1);

        assertTrue(CoopSessionStatus.format(three).contains("players 3"));
        assertTrue(CoopSessionStatus.format(emptyTable).contains("players 1"));
        assertFalse(CoopSessionStatus.format(healthy(24, 2)).contains("players"));
        assertFalse(three.warn(), "a full party is not a link problem");
    }

    /** R5-2 M3: "in this battle N pilots", and nothing at all when there is only one. */
    @Test
    void twoArenaPilotsAreNamedWhileASinglePilotLooksLikeBefore() {
        CoopSessionStatus two = new CoopSessionStatus(true, 24, 2, 0, false, 10, 0,
                CoopSessionStatus.DEFAULT_PLAYERS, 2);
        CoopSessionStatus one = new CoopSessionStatus(true, 24, 2, 0, false, 10, 0,
                CoopSessionStatus.DEFAULT_PLAYERS, 1);

        assertEquals("COOP" + DOT + "24 ms" + DOT + "2 ms" + DOT + "pilots 2" + DOT + "ok",
                CoopSessionStatus.format(two));
        assertEquals(CoopSessionStatus.format(healthy(24, 2)), CoopSessionStatus.format(one),
                "a lone pilot is the ordinary case and adds no segment");
        assertFalse(CoopSessionStatus.format(one).contains("pilots"));
    }

    @Test
    void aThreePlayerArenaNamesBothThePartyAndThePilots() {
        CoopSessionStatus status = new CoopSessionStatus(true, 24, 2, 0, false, 10, 0, 3, 3);

        String line = CoopSessionStatus.format(status);
        assertTrue(line.contains("players 3"), line);
        assertTrue(line.contains("pilots 3"), line);
        assertTrue(line.indexOf("players 3") < line.indexOf("pilots 3"), line);
        assertFalse(status.warn(), "a full arena is not a link problem");
    }

    @Test
    void aFullyTroubledRowCarriesEverySegmentInAFixedOrder() {
        CoopSessionStatus status = new CoopSessionStatus(true, 24, 9, 4, true, 5, 12, 3);

        assertEquals("COOP" + DOT + "24 ms" + DOT + "9 ms" + DOT + "loss 4%" + DOT + "tcp fallback"
                + DOT + "drop 12" + DOT + "5 Hz" + DOT + "players 3" + DOT + "warn",
                CoopSessionStatus.format(status));
    }

    @Test
    void degradedOutranksEveryWarning() {
        CoopSessionStatus status = new CoopSessionStatus(true, 640, 90, 30, true, 5, 40, 4);

        assertEquals(CoopSessionStatus.VERDICT_DEGRADED, status.verdict());
        assertFalse(status.warn());
        assertTrue(CoopSessionStatus.format(status).endsWith(CoopSessionStatus.VERDICT_DEGRADED));
    }

    @Test
    void nonsenseCountsAreClampedRatherThanDrawnAsNegatives() {
        CoopSessionStatus status = new CoopSessionStatus(true, 24, -5, -3, false, 0, -1, -2);

        assertEquals("COOP" + DOT + "24 ms" + DOT + "0 ms" + DOT + "players 0" + DOT + "ok",
                CoopSessionStatus.format(status));
    }

    @Test
    void lossIsClampedToAHundredPercent() {
        CoopSessionStatus status = new CoopSessionStatus(true, 24, 2, 500, false, 10, 0, 2);

        assertTrue(CoopSessionStatus.format(status).contains("loss 100%"));
    }
}
