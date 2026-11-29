package coop.net;

import coop.desync.CoopWorldFingerprint;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R4-2: the {@code WORLD_FINGERPRINT} envelope. The payload is five digests and a location key;
 * there is no array and no nested object, so a typos in the field order is the only wire risk, and
 * the golden payload below pins it.
 */
class CoopWorldFingerprintMessageTest {

    private static final String HASH =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String DAY =
            "1111111111111111111111111111111111111111111111111111111111111111";
    private static final String COLONIES =
            "2222222222222222222222222222222222222222222222222222222222222222";
    private static final String REP =
            "3333333333333333333333333333333333333333333333333333333333333333";
    private static final String NPC =
            "4444444444444444444444444444444444444444444444444444444444444444";

    private static CoopWorldFingerprint.Fingerprint fingerprint() {
        return new CoopWorldFingerprint.Fingerprint(HASH, DAY, COLONIES, REP, NPC);
    }

    @Test
    void payloadIsByteForByteStable() {
        CoopMessages.Message message = CoopMessages.worldFingerprint(
                "session-a", 7L, 1234L, fingerprint(), "jangala");

        assertEquals("{\"hash\":\"" + HASH + "\","
                        + "\"day\":\"" + DAY + "\","
                        + "\"colonies\":\"" + COLONIES + "\","
                        + "\"rep\":\"" + REP + "\","
                        + "\"npc\":\"" + NPC + "\","
                        + "\"systemId\":\"jangala\"}",
                message.payloadJson());
        assertEquals(CoopMessages.Type.WORLD_FINGERPRINT, message.type());
        assertEquals("session-a", message.sessionId());
    }

    @Test
    void emptySystemIdIsAnEmptyStringNotAnAbsentField() {
        CoopMessages.Message message = CoopMessages.worldFingerprint(
                "session-a", 7L, 1234L, fingerprint(), null);

        assertTrue(message.payloadJson().contains("\"systemId\":\"\""));
    }

    @Test
    void roundTripThroughTheEnvelopePreservesEveryField() {
        CoopMessages.Message encoded = CoopMessages.worldFingerprint(
                "session-a", 7L, 1234L, fingerprint(), "jangala");

        CoopMessages.WorldFingerprint decoded =
                CoopMessages.parseWorldFingerprint(CoopMessages.decode(CoopMessages.encode(encoded)));

        assertEquals(fingerprint(), decoded.fingerprint());
        assertEquals("jangala", decoded.systemId());
    }

    @Test
    void policyIsPeriodicDebugTrafficThatDoesNotSurviveTheDropEdge() {
        assertFalse(CoopMessages.isReliableOneShot(CoopMessages.Type.WORLD_FINGERPRINT),
                "the next sample is 30 s away; replaying a stale one is worse than losing it");
        assertFalse(CoopNetPump.survivesTheDropEdge(CoopMessages.Type.WORLD_FINGERPRINT));
        assertFalse(CoopNetPump.allowedDuringReconnectGrace(CoopMessages.Type.WORLD_FINGERPRINT));
        assertFalse(CoopNetPump.isControlPlane(CoopMessages.Type.WORLD_FINGERPRINT));
        assertTrue(CoopNetPump.isHighFrequency(CoopMessages.Type.WORLD_FINGERPRINT),
                "periodic background chatter logs at DEBUG");
        assertNull(CoopNetService.coalesceKey(
                        new CoopMessages.Message(CoopMessages.Type.WORLD_FINGERPRINT,
                                "session-a", 1L, 0L, "{}")),
                "a superseded fingerprint is not interchangeable with a newer one");
    }
}
