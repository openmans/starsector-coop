package coop.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R9: the drawn line and the wire shape of a chat message that carries a spot.
 *
 * <p>Two things are contracts here. The drawn line ends with the spot's tail, so the click hit test
 * and the visible text agree. The encoded body appends four fields, so a message with a spot still
 * decodes on a peer that never reads them.
 */
class CoopChatLineTest {

    @Test
    void aLineWithASpotEndsWithTheCoordinateTail() {
        CoopChatLine line = new CoopChatLine("Arthur", "go here",
                CoopChatSpot.at("Al Gebbar", 1250f, -340f));

        assertEquals("[Arthur] go here [Al Gebbar 1250, -340]", line.format());
        assertEquals("[Arthur] go here", line.head(), "the head is the measured part, without the tail space");
        assertTrue(line.hasSpot());
    }

    @Test
    void aLineWithoutASpotIsJustTheMessage() {
        CoopChatLine line = new CoopChatLine("Arthur", "regroup", null);

        assertEquals("[Arthur] regroup", line.format());
        assertFalse(line.hasSpot());
    }

    @Test
    void aMessageWithASpotRoundTripsThroughTheWire() {
        CoopChatService.ChatMessage sent = new CoopChatService.ChatMessage(
                "p1", "Arthur", "meet at the jump point", 1_000L,
                CoopChatSpot.at("Al Gebbar", 1250f, -340f));

        CoopChatService.ChatMessage decoded =
                CoopChatService.decode(CoopChatService.encode(sent));

        assertNotNull(decoded);
        assertEquals("Arthur", decoded.senderName());
        assertEquals("meet at the jump point", decoded.text());
        assertNotNull(decoded.spot(), "the spot rides along with the message");
        assertEquals("Al Gebbar", decoded.spot().place());
        assertEquals(1250f, decoded.spot().x());
        assertEquals(-340f, decoded.spot().y());
        assertEquals("[Al Gebbar 1250, -340]", CoopChatLine.of(decoded).spot().tail());
    }

    @Test
    void aMessageWithoutASpotStaysTheFourFieldBodyOlderPeersRead() {
        CoopChatService.ChatMessage plain = new CoopChatService.ChatMessage(
                "p1", "Arthur", "hello", 1_000L);

        String body = CoopChatService.encode(plain);

        assertEquals("p1|Arthur|1000|hello", body);
        assertNull(CoopChatService.decode(body).spot());
    }

    @Test
    void aFourFieldBodyFromAnOlderPeerDecodesWithNoSpot() {
        CoopChatService.ChatMessage decoded = CoopChatService.decode("p1|Arthur|1000|hello");

        assertNotNull(decoded);
        assertEquals("hello", decoded.text());
        assertNull(decoded.spot());
    }

    @Test
    void aBrokenSpotFieldCostsTheSpotNotTheMessage() {
        CoopChatService.ChatMessage decoded =
                CoopChatService.decode("p1|Arthur|1000|hello|Al Gebbar|not-a-number|-340|");

        assertNotNull(decoded);
        assertEquals("hello", decoded.text());
        assertNull(decoded.spot());
    }

    @Test
    void aMarkLineStoredByTheWindowBypassesTheSendersRateLimit() {
        CoopChatService service = new CoopChatService();
        for (int i = 0; i < CoopChatService.MAX_PER_WINDOW; i++) {
            assertNotNull(service.accept("mark", "Arthur", "mark " + i, 0L));
        }
        assertNull(service.accept("mark", "Arthur", "one too many", 0L),
                "the sender's budget is spent");

        assertNotNull(service.record(new CoopChatService.ChatMessage(
                "mark", "Arthur", "marked: Derinkuyu", 0L,
                CoopChatSpot.at("Al Gebbar", 10f, 20f))));

        assertEquals(CoopChatService.MAX_PER_WINDOW + 1, service.recent(50).size());
        assertEquals("marked: Derinkuyu", service.recent(1).get(0).text());
    }
}
