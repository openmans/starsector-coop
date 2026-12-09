package coop.cell;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The ownership tie-break: host over guest, and nothing over an equal rank. */
class CoopWriterRankTest {

    @Test
    void theHostOutranksAGuest() {
        assertTrue(CoopWriterRank.HOST.winsOver(CoopWriterRank.GUEST));
    }

    @Test
    void aGuestNeverOutranksTheHost() {
        assertFalse(CoopWriterRank.GUEST.winsOver(CoopWriterRank.HOST));
    }

    @Test
    void equalRanksNeverBeatEachOther() {
        assertFalse(CoopWriterRank.HOST.winsOver(CoopWriterRank.HOST));
        assertFalse(CoopWriterRank.GUEST.winsOver(CoopWriterRank.GUEST));
    }

    @Test
    void nothingOutranksNull() {
        assertFalse(CoopWriterRank.HOST.winsOver(null));
        assertFalse(CoopWriterRank.GUEST.winsOver(null));
    }
}
