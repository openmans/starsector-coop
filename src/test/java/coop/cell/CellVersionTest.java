package coop.cell;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The version stamp: its fields, its deep equality, and the canonical text form. */
class CellVersionTest {

    @Test
    void writerSequenceAndBaseAreCarried() {
        CellVersion base = new CellVersion("guest", 3L, null);
        CellVersion version = new CellVersion("host", 4L, base);

        assertEquals("host", version.writerId());
        assertEquals(4L, version.seq());
        assertEquals(base, version.base());
        assertFalse(version.isRoot());
    }

    @Test
    void aFirstWriteIsARoot() {
        assertTrue(new CellVersion("host", 0L, null).isRoot());
    }

    @Test
    void aBlankWriterIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new CellVersion("  ", 0L, null));
    }

    @Test
    void aNullWriterIsRejected() {
        assertThrows(NullPointerException.class, () -> new CellVersion(null, 0L, null));
    }

    @Test
    void aNegativeSequenceNumberIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new CellVersion("host", -1L, null));
    }

    @Test
    void equalityIsDeepInTheBase() {
        CellVersion root = new CellVersion("host", 0L, null);
        CellVersion grown = new CellVersion("host", 1L, root);

        assertNotEquals(grown, new CellVersion("host", 1L, new CellVersion("guest", 0L, null)));
        assertNotEquals(grown, new CellVersion("host", 1L, null));
        assertEquals(grown, new CellVersion("host", 1L, new CellVersion("host", 0L, null)),
                "two equal roots make equal successors");
    }

    @Test
    void theCanonicalFormRoundTripsAChain() {
        CellVersion version = new CellVersion("host",
                9L,
                new CellVersion("guest", 4L,
                        new CellVersion("guest", 2L, null)));

        String text = version.toString();

        assertEquals("host#9@guest#4@guest#2", text);
        assertEquals(version, CellVersion.parse(text));
    }

    @Test
    void delimitersInTheWriterIdAreEscapedAndRoundTrip() {
        CellVersion version = new CellVersion("a#b@c\\d", 12L, new CellVersion("e#f", 3L, null));

        String text = version.toString();

        assertEquals("a\\#b\\@c\\\\d#12@e\\#f#3", text);
        assertEquals(version, CellVersion.parse(text));
    }

    @Test
    void theCanonicalFormIsDeterministic() {
        CellVersion version = new CellVersion("host", 9L, new CellVersion("guest", 4L, null));

        assertEquals(version.toString(), version.toString());
        assertEquals(version.toString(), new CellVersion("host", 9L, new CellVersion("guest", 4L, null)).toString());
    }

    @Test
    void parseRejectsEmptyAndDirectionlessText() {
        assertThrows(IllegalArgumentException.class, () -> CellVersion.parse(""));
        assertThrows(IllegalArgumentException.class, () -> CellVersion.parse("host"));
        assertThrows(IllegalArgumentException.class, () -> CellVersion.parse("host#"));
        assertThrows(IllegalArgumentException.class, () -> CellVersion.parse("#1"));
        assertThrows(IllegalArgumentException.class, () -> CellVersion.parse("host#1@"));
        assertThrows(IllegalArgumentException.class, () -> CellVersion.parse("host#1@#2"));
    }

    @Test
    void parseRejectsANonCanonicalSequenceNumber() {
        assertThrows(IllegalArgumentException.class, () -> CellVersion.parse("host#01"));
        assertThrows(IllegalArgumentException.class, () -> CellVersion.parse("host#-1"));
        assertThrows(IllegalArgumentException.class, () -> CellVersion.parse("host#+1"));
        assertThrows(IllegalArgumentException.class,
                () -> CellVersion.parse("host#99999999999999999999"));
    }

    @Test
    void parseRejectsTrailingJunkAndBadEscapes() {
        assertThrows(IllegalArgumentException.class, () -> CellVersion.parse("host#1junk"));
        assertThrows(IllegalArgumentException.class, () -> CellVersion.parse("host#1\\"));
        assertThrows(IllegalArgumentException.class, () -> CellVersion.parse("ho\\qst#1"));
        assertThrows(IllegalArgumentException.class, () -> CellVersion.parse("ho@st#1"));
    }

    @Test
    void parseRejectsNull() {
        assertThrows(NullPointerException.class, () -> CellVersion.parse(null));
    }

    @Test
    void parseOfARootCarriesNoBase() {
        CellVersion version = CellVersion.parse("host#0");

        assertNull(version.base());
        assertTrue(version.isRoot());
        assertEquals(0L, version.seq());
    }
}
