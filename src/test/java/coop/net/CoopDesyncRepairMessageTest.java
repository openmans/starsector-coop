package coop.net;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two optional wire additions this phase makes: R8.5's {@code where} on {@code PAUSE_INTENT} and
 * R8.8's {@code CANONICAL_REQUEST}. Both are additive - a frame built by the old overloads must stay
 * byte-identical to the shipped shape - and both are tolerant on decode.
 */
class CoopDesyncRepairMessageTest {

    @Test
    void aPauseIntentWithoutAPlaceIsByteIdenticalToTheOldShape() {
        CoopMessages.Message oldShape = CoopMessages.pauseIntent(
                "session-a", 7L, 1000L, CoopMessages.PauseSource.SCREEN, true, 3L,
                CoopMessages.PauseReason.SCREEN, "FLEET");
        CoopMessages.Message explicitNull = CoopMessages.pauseIntent(
                "session-a", 7L, 1000L, CoopMessages.PauseSource.SCREEN, true, 3L,
                CoopMessages.PauseReason.SCREEN, "FLEET", null);

        assertEquals(oldShape.payloadJson(), explicitNull.payloadJson());
        assertFalse(oldShape.payloadJson().contains("where"), oldShape.payloadJson());
        assertEquals("FLEET", CoopMessages.payload(oldShape).optionalString("target", ""));
    }

    @Test
    void aPauseIntentCarriesTheLocationToken() {
        CoopMessages.Message message = CoopMessages.pauseIntent(
                "session-a", 7L, 1000L, CoopMessages.PauseSource.SCREEN, true, 3L,
                CoopMessages.PauseReason.TRADE, "Кумовская верфь", "station:Кумовская верфь");

        assertEquals("station:Кумовская верфь",
                CoopMessages.payload(message).optionalString("where", ""));
        assertEquals("TRADE", CoopMessages.payload(message).optionalString("reason", ""));
        assertEquals("Кумовская верфь", CoopMessages.payload(message).optionalString("target", ""));
    }

    @Test
    void aPlaceWithoutAReasonStillTravels() {
        // The host's banner shows "Пауза · клиент Артур · Al Gebbar" even when the engine refused to
        // name the screen; the reason field stays absent, exactly like an old frame.
        CoopMessages.Message message = CoopMessages.pauseIntent(
                "session-a", 8L, 1000L, CoopMessages.PauseSource.SCREEN, true, 4L,
                CoopMessages.PauseReason.NONE, "", "system:Al Gebbar");

        CoopMessages.Payload payload = CoopMessages.payload(message);
        assertEquals("system:Al Gebbar", payload.optionalString("where", ""));
        assertFalse(message.payloadJson().contains("\"reason\""), message.payloadJson());
    }

    @Test
    void aCanonicalRequestRoundTripsAndTrimsItsComponent() {
        CoopMessages.Message message = CoopMessages.canonicalRequest(
                "session-a", 9L, 1000L, "  colonies ");

        CoopMessages.CanonicalRequest request = CoopMessages.parseCanonicalRequest(message);
        assertEquals("colonies", request.component());
        assertEquals(CoopMessages.Type.CANONICAL_REQUEST, message.type());
    }

    @Test
    void anEmptyCanonicalRequestBodyDecodesAsAnEmptyComponentRatherThanThrowing() {
        CoopMessages.Message message = new CoopMessages.Message(
                CoopMessages.Type.CANONICAL_REQUEST, "session-a", 1L, 0L, "{}");

        assertEquals("", CoopMessages.parseCanonicalRequest(message).component());
    }

    @Test
    void onlyTheFourFingerprintComponentsAreValidRepairTargets() {
        assertTrue(coop.desync.CoopWorldFingerprint.isComponent("day"));
        assertTrue(coop.desync.CoopWorldFingerprint.isComponent("colonies"));
        assertTrue(coop.desync.CoopWorldFingerprint.isComponent("rep"));
        assertTrue(coop.desync.CoopWorldFingerprint.isComponent("npc"));
        assertFalse(coop.desync.CoopWorldFingerprint.isComponent("credits"));
        assertFalse(coop.desync.CoopWorldFingerprint.isComponent(""));
        assertFalse(coop.desync.CoopWorldFingerprint.isComponent(null));
    }
}
