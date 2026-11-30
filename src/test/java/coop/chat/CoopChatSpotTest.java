package coop.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R9: the coordinate tail a chat line ends with. The exact string is a contract - it is what the
 * window draws, what the click hit-tests and what {@code CoopChatSpot.parseTail} reads back - so it
 * is asserted literally rather than by shape.
 */
class CoopChatSpotTest {

    @Test
    void theTailIsThePlaceThenTheRoundedCoordinates() {
        CoopChatSpot spot = CoopChatSpot.at("Al Gebbar", 1250.4f, -340.4f);

        assertEquals("[Al Gebbar 1250, -340]", spot.tail());
        assertEquals("1250, -340", spot.coordinatesText());
    }

    @Test
    void aSpotWithoutAPlaceIsJustTheNumbers() {
        assertEquals("[1250, -340]", CoopChatSpot.at("", 1250f, -340f).tail());
    }

    @Test
    void theTailParsesBackToTheSameSpot() {
        CoopChatSpot spot = CoopChatSpot.at("Al Gebbar", 1250f, -340f);

        CoopChatSpot parsed = CoopChatSpot.parseTail("[Arthur] go here " + spot.tail());

        assertNotNull(parsed);
        assertEquals("Al Gebbar", parsed.place());
        assertEquals(1250f, parsed.x());
        assertEquals(-340f, parsed.y());
        assertFalse(parsed.hasEntity(), "a parsed tail names a point, not an entity");
    }

    @Test
    void aPlaceWithSpacesSurvivesBecauseTheParseRunsFromTheRight() {
        CoopChatSpot parsed = CoopChatSpot.parseTail("[Pilot] meet at [Corvus Jump Point 12, 34]");

        assertNotNull(parsed);
        assertEquals("Corvus Jump Point", parsed.place());
        assertEquals(12f, parsed.x());
        assertEquals(34f, parsed.y());
    }

    @Test
    void proseEndingInBracketsIsNotATail() {
        assertNull(CoopChatSpot.parseTail("[Arthur] done [see log]"));
        assertNull(CoopChatSpot.parseTail("[Arthur] wait [Done]"));
        assertNull(CoopChatSpot.parseTail("[Arthur] 1250, -340"));
        assertNull(CoopChatSpot.parseTail(""));
        assertNull(CoopChatSpot.parseTail(null));
    }

    @Test
    void anExponentIsNotACoordinate() {
        // A grouped number ("1 250") is read as place "1" plus x 250 - that is what a place-then-number
        // tail means; an exponent has no such reading, so it is prose.
        assertNull(CoopChatSpot.parseTail("[Pilot] x [1e5, 340]"));
        assertNull(CoopChatSpot.parseTail("[Pilot] x [., 340]"));
    }

    @Test
    void stripTailLeavesTheSentence() {
        assertEquals("[Arthur] go here",
                CoopChatSpot.stripTail("[Arthur] go here [Al Gebbar 1250, -340]"));
        assertEquals("[Arthur] no tail here", CoopChatSpot.stripTail("[Arthur] no tail here"));
    }

    @Test
    void bracketsInAPlaceNameAreDroppedSoTheTailStaysParseable() {
        CoopChatSpot spot = CoopChatSpot.at("Al [Geb]bar, 4", 1f, 2f);

        CoopChatSpot parsed = CoopChatSpot.parseTail(spot.tail());

        assertNotNull(parsed, "the tail the window would draw must parse: " + spot.tail());
        assertEquals("Al Gebbar 4", parsed.place());
    }

    @Test
    void anEntitySpotKnowsItCanLayACourse() {
        CoopChatSpot spot = CoopChatSpot.ofEntity("Al Gebbar", 1f, 2f, "station-1");

        assertTrue(spot.hasEntity());
        assertEquals("station-1", spot.entityId());
        assertTrue(CoopChatSpot.at("Al Gebbar", 1f, 2f).hasEntity() == false);
    }
}
