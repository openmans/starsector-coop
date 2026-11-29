package coop.desync;

import coop.net.CoopConnectionRole;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R4-2: the three report artefacts. The marker is the one a support thread is built on, so the test
 * that matters most is the one that keeps it a single line with both hashes and the code.
 */
class CoopWorldFingerprintReportTest {

    private static final String LOCAL = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String REMOTE = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

    @Test
    void feedLineNamesTheComponentInBothLanguages() {
        String ru = CoopWorldFingerprintReport.feedLine(true, CoopWorldFingerprint.COMPONENT_COLONIES,
                LOCAL, REMOTE);
        String en = CoopWorldFingerprintReport.feedLine(false, CoopWorldFingerprint.COMPONENT_COLONIES,
                LOCAL, REMOTE);

        assertTrue(ru.contains("миры разошлись"), ru);
        assertTrue(ru.contains("колонии"), ru);
        assertTrue(ru.contains("0123456789ab"), "the abbreviated local hash");
        assertTrue(ru.contains("fedcba987654"), "the abbreviated remote hash");
        assertTrue(en.contains("worlds diverged"), en);
        assertTrue(en.contains("colonies"), en);
        assertTrue(en.contains("0123456789ab"), en);
        assertFalse(en.contains(LOCAL), "the feed line is abbreviated; the full hash is on the marker");
    }

    @Test
    void everyComponentHasBothLabels() {
        assertEquals("campaign clock", CoopWorldFingerprintReport.labelEn(CoopWorldFingerprint.COMPONENT_DAY));
        assertEquals("colonies", CoopWorldFingerprintReport.labelEn(CoopWorldFingerprint.COMPONENT_COLONIES));
        assertEquals("reputation", CoopWorldFingerprintReport.labelEn(CoopWorldFingerprint.COMPONENT_REPUTATION));
        assertEquals("NPC fleets", CoopWorldFingerprintReport.labelEn(CoopWorldFingerprint.COMPONENT_NPC));
        assertEquals("время кампании", CoopWorldFingerprintReport.labelRu(CoopWorldFingerprint.COMPONENT_DAY));
        assertEquals("колонии", CoopWorldFingerprintReport.labelRu(CoopWorldFingerprint.COMPONENT_COLONIES));
        assertEquals("репутация", CoopWorldFingerprintReport.labelRu(CoopWorldFingerprint.COMPONENT_REPUTATION));
        assertEquals("NPC-флоты", CoopWorldFingerprintReport.labelRu(CoopWorldFingerprint.COMPONENT_NPC));
        assertEquals("<none>", CoopWorldFingerprintReport.labelEn(null));
    }

    @Test
    void warnLineCarriesTheFullHashPairAndTheComponent() {
        String line = CoopWorldFingerprintReport.warnLine(
                CoopWorldFingerprint.COMPONENT_REPUTATION, LOCAL, REMOTE);

        assertTrue(line.contains("component=rep"), line);
        assertTrue(line.contains("localHash=" + LOCAL), line);
        assertTrue(line.contains("remoteHash=" + REMOTE), line);
        assertFalse(line.contains("\n"), line);
    }

    @Test
    void markerLineIsOneLineWithTheCodeAndBothFullHashes() {
        String line = CoopWorldFingerprintReport.markerLine("session-a", CoopConnectionRole.GUEST,
                "Guest", "Host", CoopWorldFingerprint.COMPONENT_COLONIES, LOCAL, REMOTE);

        assertTrue(line.startsWith("[COOP-DOCTOR]"), line);
        assertTrue(line.contains("code=COOP-DESYNC"), line);
        assertTrue(line.contains("sessionId=session-a"), line);
        assertTrue(line.contains("role=GUEST"), line);
        assertTrue(line.contains("component=colonies"), line);
        assertTrue(line.contains("localHash=" + LOCAL), line);
        assertTrue(line.contains("remoteHash=" + REMOTE), line);
        assertEquals(1, line.lines().count());
    }

    @Test
    void markerLineEscapesNamesThatCouldBreakTheSingleLine() {
        String line = CoopWorldFingerprintReport.markerLine("session-a", CoopConnectionRole.HOST,
                "A \"name\"\nwith a newline", "Host", CoopWorldFingerprint.COMPONENT_DAY, LOCAL, REMOTE);

        assertEquals(1, line.lines().count());
        assertTrue(line.contains("local=\"A \\\"name\\\"\\nwith a newline\""), line);
    }

    @Test
    void abbreviateNeverTurnsAMissingHashIntoAnEmptyParenthesis() {
        assertEquals("<none>", CoopWorldFingerprintReport.abbreviate(null));
        assertEquals("<none>", CoopWorldFingerprintReport.abbreviate(""));
        assertEquals("abcd", CoopWorldFingerprintReport.abbreviate("abcd"));
    }
}
