package coop.cell;

import coop.interest.CoopCell;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The bridge from an interest cell to the string key leases and versions are stored under. */
class CoopCellKeyTest {

    @Test
    void aSystemCellKeyCarriesTheKindAndTheId() {
        assertEquals("SYSTEM:jangala", CoopCellKey.of(CoopCell.system("jangala")));
    }

    @Test
    void theHyperspaceCellHasItsOwnKey() {
        assertEquals("HYPER:HYPER", CoopCellKey.of(CoopCell.hyper()));
    }

    @Test
    void aSystemNamedLikeHyperspaceDoesNotCollideWithIt() {
        assertNotEquals(CoopCellKey.of(CoopCell.hyper()), CoopCellKey.of(CoopCell.system("HYPER")));
    }

    @Test
    void theKeyIsStableForEqualCells() {
        assertEquals(
                CoopCellKey.of(CoopCell.system("jangala")),
                CoopCellKey.of(CoopCell.system("jangala")));
    }

    @Test
    void aNullCellIsRejected() {
        assertThrows(NullPointerException.class, () -> CoopCellKey.of(null));
    }
}
