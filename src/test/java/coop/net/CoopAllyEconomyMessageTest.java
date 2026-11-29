package coop.net;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code ALLY_ECONOMY} on the wire: the body is seven floats, the reader is required to survive a
 * peer that sends fewer of them, and the type must not be mistaken for campaign replication.
 */
class CoopAllyEconomyMessageTest {

    @Test
    void roundTripsThroughTheEnvelope() {
        CoopMessages.Message message = CoopMessages.allyEconomy("session-a", 7L, 1234L,
                1234f, -12.5f, 890f, 2000f, 3.2f, 145f, 300f);

        assertEquals(CoopMessages.Type.ALLY_ECONOMY, message.type());

        CoopMessages.Message decoded = CoopMessages.decode(CoopMessages.encode(message));
        assertEquals(CoopMessages.Type.ALLY_ECONOMY, decoded.type());
        assertEquals("session-a", decoded.sessionId());
        assertEquals(7L, decoded.seq());
        assertEquals(1234L, decoded.sentAtMillis());

        CoopMessages.AllyEconomy body = CoopMessages.parseAllyEconomy(decoded);
        assertNotNull(body, "a body this reader wrote must read back");
        assertEquals(1234f, body.supplies());
        assertEquals(-12.5f, body.suppliesPerDay());
        assertEquals(890f, body.fuel());
        assertEquals(2000f, body.fuelMax());
        assertEquals(3.2f, body.fuelPerLightYear());
        assertEquals(145f, body.cargoUsed());
        assertEquals(300f, body.cargoMax());
    }

    /** The dot form, quoted, in the order the type's javadoc documents. */
    @Test
    void payloadIsStable() {
        CoopMessages.Message message = CoopMessages.allyEconomy("s", 1L, 0L,
                1234f, -12.5f, 890f, 2000f, 3.2f, 145f, 300f);

        assertEquals("{\"supplies\":\"1234.0\",\"suppliesPerDay\":\"-12.5\",\"fuel\":\"890.0\","
                + "\"fuelMax\":\"2000.0\",\"fuelPerLightYear\":\"3.2\",\"cargoUsed\":\"145.0\","
                + "\"cargoMax\":\"300.0\"}", message.payloadJson());
    }

    /** A non-finite reading is written as zero rather than shipped as a token the panel must special-case. */
    @Test
    void nonFiniteValuesAreWrittenAsZero() {
        CoopMessages.Message message = CoopMessages.allyEconomy("s", 1L, 0L,
                Float.NaN, Float.POSITIVE_INFINITY, 1f, 2f, 3f, 4f, 5f);

        assertTrue(message.payloadJson().contains("\"supplies\":\"0.0\""), message.payloadJson());
        assertTrue(message.payloadJson().contains("\"suppliesPerDay\":\"0.0\""), message.payloadJson());
        CoopMessages.AllyEconomy body = CoopMessages.parseAllyEconomy(message);
        assertEquals(0f, body.supplies());
    }

    /** An older peer's body cannot know the new keys; a partial one must still be readable. */
    @Test
    void missingFieldsReadAsZero() {
        CoopMessages.Message message = new CoopMessages.Message(CoopMessages.Type.ALLY_ECONOMY,
                "session-a", 2L, 0L, "{\"supplies\":\"50.0\",\"fuel\":\"10.0\"}");

        CoopMessages.AllyEconomy body = CoopMessages.parseAllyEconomy(message);

        assertNotNull(body);
        assertEquals(50f, body.supplies());
        assertEquals(10f, body.fuel());
        assertEquals(0f, body.suppliesPerDay());
        assertEquals(0f, body.cargoMax());
    }

    /** Bare numbers are accepted as well as quoted strings, and a bare integer is still an integer. */
    @Test
    void bareIntegersAreRead() {
        CoopMessages.Message message = new CoopMessages.Message(CoopMessages.Type.ALLY_ECONOMY,
                "session-a", 2L, 0L, "{\"supplies\":\"12.5\",\"fuel\":7}");

        CoopMessages.AllyEconomy body = CoopMessages.parseAllyEconomy(message);

        assertNotNull(body);
        assertEquals(12.5f, body.supplies());
        assertEquals(7f, body.fuel());
    }

    /**
     * {@code CoopJson} has no bare decimal: a body written as {@code {"supplies":12.5}} is not this
     * transport's grammar, and the reader answers "not an economy sample" rather than guessing.
     */
    @Test
    void aBareDecimalBodyIsNotThisGrammar() {
        assertNull(CoopMessages.parseAllyEconomy(new CoopMessages.Message(
                CoopMessages.Type.ALLY_ECONOMY, "session-a", 2L, 0L, "{\"supplies\":12.5}")));
    }

    /** One bad number must cost that number, not the whole panel. */
    @Test
    void unreadableValuesDegradeToZero() {
        CoopMessages.Message message = new CoopMessages.Message(CoopMessages.Type.ALLY_ECONOMY,
                "session-a", 2L, 0L,
                "{\"supplies\":\"lots\",\"fuel\":\"12.5\",\"cargoUsed\":\"n/a\"}");

        CoopMessages.AllyEconomy body = CoopMessages.parseAllyEconomy(message);

        assertNotNull(body);
        assertEquals(0f, body.supplies());
        assertEquals(12.5f, body.fuel());
        assertEquals(0f, body.cargoUsed());
    }

    /** Not an economy body at all: the honest answer is "draw nothing", not a panel of zeroes. */
    @Test
    void aBodyWithoutAnyKnownKeyReadsAsNull() {
        assertNull(CoopMessages.parseAllyEconomy(new CoopMessages.Message(
                CoopMessages.Type.ALLY_ECONOMY, "session-a", 3L, 0L, "{}")));
        assertNull(CoopMessages.parseAllyEconomy(new CoopMessages.Message(
                CoopMessages.Type.ALLY_ECONOMY, "session-a", 3L, 0L, "{\"other\":1}")));
    }

    /** Malformed payload JSON and a null message are both "no panel", never an exception. */
    @Test
    void malformedPayloadReadsAsNull() {
        assertNull(CoopMessages.parseAllyEconomy(new CoopMessages.Message(
                CoopMessages.Type.ALLY_ECONOMY, "session-a", 4L, 0L, "not json at all")));
        assertNull(CoopMessages.parseAllyEconomy(null));
    }
}
