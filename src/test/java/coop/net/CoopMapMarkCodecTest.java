package coop.net;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8.1 wire codec: the {@code MAP_MARK} body must survive the trip exactly, and must still be usable
 * when it arrives half-written.
 *
 * <p>Two properties are load-bearing and neither is visible from the feature's own code: the label
 * is <em>bounded</em>, because a HUD row and a feed line are drawn from it, and the decoder is
 * <em>tolerant</em>, because a frame built by a slightly different producer must degrade to a usable
 * mark rather than to an exception thrown inside the campaign tick.
 */
class CoopMapMarkCodecTest {

    private static final CoopMessages.Message SENT = CoopMessages.mapMark(
            "session-a", 17L, 1_000L, "system_geb", 240f, -130.5f, "Derinkuyu", 990L, "Артур");

    @Test
    void roundTripsEveryField() {
        CoopMessages.MapMark mark = CoopMessages.parseMapMark(SENT);

        assertNotNull(mark);
        assertEquals(CoopMessages.Type.MAP_MARK, SENT.type());
        assertEquals("system_geb", mark.locationId());
        assertEquals(240f, mark.x(), 0.001f);
        assertEquals(-130.5f, mark.y(), 0.001f);
        assertEquals("Derinkuyu", mark.label());
        assertEquals(990L, mark.createdAtMillis());
        assertEquals("Артур", mark.senderName());
        assertTrue(mark.hasLabel());
    }

    /**
     * The body is the documented six-field pipe form, in this order. Pinned literally because a
     * second producer (a future UI entry point) has to agree with this one byte for byte.
     */
    @Test
    void bodyIsTheDocumentedSixFields() {
        String body = CoopMessages.mapMarkBody("system_geb", 240f, -130.5f, "Derinkuyu", 990L, "Артур");

        assertEquals(6, body.split("\\|", -1).length, body);
        assertTrue(body.startsWith("system_geb|240.0|-130.5|Derinkuyu|990|"), body);

        CoopMessages.Message message = CoopMessages.mapMark("session-a", 17L, 1_000L, "system_geb",
                240f, -130.5f, "Derinkuyu", 990L, "Артур");
        assertEquals(body, CoopMessages.parseBody(message),
                "the factory writes exactly the body the pure builder spells");
    }

    @Test
    void labelIsTruncatedToTheWireLimit() {
        String longLabel = "A".repeat(CoopMessages.MAP_MARK_MAX_LABEL + 30);

        CoopMessages.MapMark mark = CoopMessages.parseMapMark(CoopMessages.mapMark(
                "session-a", 1L, 0L, "system_geb", 0f, 0f, longLabel, 1L, "Sender"));

        assertNotNull(mark);
        assertEquals(CoopMessages.MAP_MARK_MAX_LABEL, mark.label().length(), mark.label());
        assertEquals(longLabel.substring(0, CoopMessages.MAP_MARK_MAX_LABEL), mark.label());
    }

    /** A pipe in a label would shift every field after it, so the field is sanitised, not escaped. */
    @Test
    void pipesAndLineBreaksInALabelCannotShiftTheFields() {
        CoopMessages.MapMark mark = CoopMessages.parseMapMark(CoopMessages.mapMark(
                "session-a", 1L, 0L, "system_geb", 5f, 6f, "a|b\nc", 7L, "S|ender"));

        assertNotNull(mark);
        assertEquals("a/b c", mark.label());
        assertEquals("S/ender", mark.senderName());
        assertEquals(5f, mark.x(), 0.001f);
        assertEquals(7L, mark.createdAtMillis());
    }

    /** Fewer fields than the current shape - an older producer - fills the tail with defaults. */
    @Test
    void shortBodyDecodesWithDefaults() {
        CoopMessages.MapMark mark = CoopMessages.parseMapMark(
                CoopMessages.bodyMessage(CoopMessages.Type.MAP_MARK, "s", 3L, 4_000L,
                        "system_geb|12.5|8"));

        assertNotNull(mark);
        assertEquals("system_geb", mark.locationId());
        assertEquals(12.5f, mark.x(), 0.001f);
        assertEquals(8f, mark.y(), 0.001f);
        assertEquals("", mark.label());
        assertFalse(mark.hasLabel());
        // The envelope's stamp is the honest fallback: it is when the sender's frame was written.
        assertEquals(4_000L, mark.createdAtMillis());
        assertEquals("", mark.senderName());
    }

    @Test
    void unparsableNumbersReadAsZeroInsteadOfThrowing() {
        CoopMessages.MapMark mark = CoopMessages.parseMapMark(
                CoopMessages.bodyMessage(CoopMessages.Type.MAP_MARK, "s", 1L, 0L,
                        "loc|x|y|L|nan|S"));

        assertNotNull(mark);
        assertEquals(0f, mark.x(), 0.001f);
        assertEquals(0f, mark.y(), 0.001f);
        assertEquals(0L, mark.createdAtMillis());
        assertEquals("L", mark.label());
    }

    @Test
    void noBodyIsNotAMark() {
        assertNull(CoopMessages.parseMapMark(new CoopMessages.Message(
                CoopMessages.Type.MAP_MARK, "s", 1L, 0L, "{}")));
        assertNull(CoopMessages.parseMapMark(CoopMessages.bodyMessage(
                CoopMessages.Type.MAP_MARK, "s", 1L, 0L, "   ")));
        assertNull(CoopMessages.parseMapMark(null));
    }

    /**
     * The two policy tables a new one-shot type owes an argument to. The pump's table is
     * package-private and this test lives in {@code coop.net}, so both answers are asserted against
     * the production switches rather than against a copy.
     */
    @Test
    void aMapMarkIsReliableAndSurvivesTheDropEdge() {
        assertTrue(CoopMessages.isReliableOneShot(CoopMessages.Type.MAP_MARK),
                "a lost mark is a player pointing at nothing; nothing re-sends it");
        assertTrue(CoopNetPump.survivesTheDropEdge(CoopMessages.Type.MAP_MARK),
                "the marked spot has not moved since the socket died");
        assertFalse(CoopNetPump.isHighFrequency(CoopMessages.Type.MAP_MARK),
                "one press per session is an event, not a stream: it stays at INFO");
    }
}
