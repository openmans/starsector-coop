package coop.interest;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cell value type: a system cell is keyed by the system id, hyperspace is one cell with a fixed
 * id, and a cell never compares equal to a cell of another kind.
 */
class CoopCellTest {

    @Test
    void aSystemCellCarriesTheSystemId() {
        CoopCell cell = CoopCell.system("jangala");

        assertEquals(CoopCellKind.SYSTEM, cell.kind());
        assertEquals("jangala", cell.id());
        assertTrue(!cell.isHyper());
    }

    @Test
    void theHyperspaceCellIsOneFixedCell() {
        CoopCell cell = CoopCell.hyper();

        assertEquals(CoopCellKind.HYPER, cell.kind());
        assertEquals(CoopCell.HYPER_ID, cell.id());
        assertTrue(cell.isHyper());
        assertEquals(CoopCell.hyper(), cell, "two hyperspace cells must be the same cell");
    }

    @Test
    void hyperspaceRefusesAnyIdOtherThanItsOwn() {
        assertThrows(IllegalArgumentException.class,
                () -> new CoopCell(CoopCellKind.HYPER, "somewhere"));
    }

    @Test
    void aCellNeedsAKindAndANonBlankId() {
        assertThrows(NullPointerException.class, () -> new CoopCell(null, "jangala"));
        assertThrows(NullPointerException.class, () -> new CoopCell(CoopCellKind.SYSTEM, null));
        assertThrows(IllegalArgumentException.class, () -> CoopCell.system(" "));
        assertThrows(IllegalArgumentException.class, () -> CoopCell.system(""));
    }

    @Test
    void theSameSystemIdIsTheSameCellAndADifferentOneIsNot() {
        assertEquals(CoopCell.system("jangala"), CoopCell.system("jangala"));
        assertNotEquals(CoopCell.system("jangala"), CoopCell.system("corvus"));
    }

    @Test
    void kindIsPartOfCellIdentity() {
        // A system that happens to be called HYPER is still not the hyperspace cell.
        assertNotEquals(CoopCell.hyper(), CoopCell.system(CoopCell.HYPER_ID));
    }

    @Test
    void presenceKeepsItsIdentityAndMeasuresDistance() {
        CoopPlayerPresence a = new CoopPlayerPresence("host", CoopCell.system("jangala"), 0f, 0f);
        CoopPlayerPresence b = new CoopPlayerPresence("guest", CoopCell.system("jangala"), 300f, 400f);
        CoopPlayerPresence other = new CoopPlayerPresence("guest", CoopCell.system("corvus"), 300f, 400f);

        assertEquals(500f, a.distanceTo(b), 0.01f);
        assertTrue(a.sameCellAs(b));
        assertTrue(!a.sameCellAs(other));
        assertTrue(!a.sameCellAs(null));
    }

    @Test
    void presenceRejectsABlankPlayerIdOrMissingCell() {
        assertThrows(IllegalArgumentException.class,
                () -> new CoopPlayerPresence("", CoopCell.hyper(), 0f, 0f));
        assertThrows(NullPointerException.class,
                () -> new CoopPlayerPresence(null, CoopCell.hyper(), 0f, 0f));
        assertThrows(NullPointerException.class,
                () -> new CoopPlayerPresence("host", null, 0f, 0f));
    }
}
