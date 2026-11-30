package coop.net;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8.3 wire shape: the {@code SAVE_STATUS} body round-trips, a hostile or truncated body degrades to
 * an unusable report rather than an exception, and the type is classified on every policy table a new
 * message owes an answer to (see {@code CoopMessageTypePolicyTest} for the full registry).
 */
class CoopSaveStatusCodecTest {

    @Test
    void theBodyRoundTrips() {
        CoopMessages.Message sent = CoopMessages.saveStatus("session-a", 7L, 12_000L,
                3L, 11_500L, "host save");

        assertEquals(CoopMessages.Type.SAVE_STATUS, sent.type());
        assertTrue(sent.payloadJson().contains("3|11500|host save"),
                "the body is carried verbatim inside the envelope: " + sent.payloadJson());

        CoopMessages.SaveStatus parsed = CoopMessages.parseSaveStatus(sent);
        assertNotNull(parsed);
        assertEquals(3L, parsed.seq());
        assertEquals(11_500L, parsed.atMillis());
        assertEquals("host save", parsed.reason());
    }

    @Test
    void theReasonIsSanitisedAndCutAtTheWireLimit() {
        String reason = "a|b\nc" + "x".repeat(CoopMessages.SAVE_STATUS_MAX_REASON);
        CoopMessages.Message sent = CoopMessages.saveStatus("session-a", 1L, 0L, 1L, 0L, reason);
        CoopMessages.SaveStatus parsed = CoopMessages.parseSaveStatus(sent);

        assertNotNull(parsed);
        assertFalse(parsed.reason().contains("|"), "a pipe would shift every field after it");
        assertFalse(parsed.reason().contains("\n"));
        assertEquals(CoopMessages.SAVE_STATUS_MAX_REASON, parsed.reason().length());
        assertEquals("a/b c", parsed.reason().substring(0, 5));
    }

    @Test
    void anUnreadableBodyIsAnEmptyReportNotAnException() {
        CoopMessages.SaveStatus parsed = CoopMessages.parseSaveStatus(
                CoopMessages.bodyMessage(CoopMessages.Type.SAVE_STATUS, "session-a", 1L, 4_000L, ""));
        assertNotNull(parsed);
        assertEquals(0L, parsed.seq(), "sequence 0 can never complete a round");
        assertEquals(4_000L, parsed.atMillis(), "the envelope stamp is the fallback clock");
        assertEquals("", parsed.reason());

        assertNull(CoopMessages.parseSaveStatus(null));
    }

    @Test
    void theTypeIsClassifiedWhereANewMessageMustBe() {
        assertTrue(CoopMessages.isReliableOneShot(CoopMessages.Type.SAVE_STATUS),
                "nothing re-derives the partner's completed save");
        assertTrue(CoopNetPump.survivesTheDropEdge(CoopMessages.Type.SAVE_STATUS),
                "the fact stays true across a socket replacement");
        assertFalse(CoopNetPump.isHighFrequency(CoopMessages.Type.SAVE_STATUS),
                "a save is an event, not a stream; INFO is the level it belongs at");
        assertFalse(CoopNetPump.isControlPlane(CoopMessages.Type.SAVE_STATUS),
                "it only speaks inside a live session");
    }
}
