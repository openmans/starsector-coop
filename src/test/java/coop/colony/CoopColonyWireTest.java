package coop.colony;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The R10 governance codec that rides the existing {@code DIALOG_VOTE} control message. */
class CoopColonyWireTest {

    @Test
    void aMessageRoundTripsThroughTheDialogVoteBody() {
        String body = CoopColonyWire.encode(CoopColonyWire.Kind.VOTE_REQUEST,
                "host:colonyvote:1", "DEMOLISH_INDUSTRY", "market_eos",
                "industry removed: heavyindustry", "Host", "30000", "host");

        assertTrue(CoopColonyWire.isGovernance(body));
        CoopColonyWire.GovMessage decoded = CoopColonyWire.decode(body);

        assertEquals(CoopColonyWire.Kind.VOTE_REQUEST, decoded.kind());
        assertEquals("host:colonyvote:1", decoded.field(0));
        assertEquals("industry removed: heavyindustry", decoded.field(3));
        assertEquals(30_000L, decoded.longField(5, -1L));
        assertEquals("host", decoded.field(6));
    }

    @Test
    void delimitersInIdsSurvive() {
        String body = CoopColonyWire.encode(CoopColonyWire.Kind.SYSTEM_CLAIM,
                "sys|tem\\one", "player|1", "Артур");

        CoopColonyWire.GovMessage decoded = CoopColonyWire.decode(body);

        assertEquals("sys|tem\\one", decoded.field(0));
        assertEquals("player|1", decoded.field(1));
        assertEquals("Артур", decoded.field(2));
    }

    @Test
    void aReplyIsEitherTrueOrFalse() {
        CoopColonyWire.GovMessage approved = CoopColonyWire.decode(
                CoopColonyWire.encode(CoopColonyWire.Kind.VOTE_REPLY, "id", "true"));
        CoopColonyWire.GovMessage refused = CoopColonyWire.decode(
                CoopColonyWire.encode(CoopColonyWire.Kind.VOTE_REPLY, "id", "false"));

        assertTrue(approved.booleanField(1));
        assertFalse(refused.booleanField(1));
    }

    @Test
    void anotherDialogsBodyIsNotOurs() {
        assertFalse(CoopColonyWire.isGovernance("open|5|speaker"));
        assertNull(CoopColonyWire.decode("open|5|speaker"));
        assertFalse(CoopColonyWire.isGovernance(""));
        assertNull(CoopColonyWire.decode(null));
    }

    @Test
    void anUnknownKindOrTruncatedBodyIsDroppedNotThrown() {
        assertNull(CoopColonyWire.decode(CoopColonyWire.PREFIX + "|NOT_A_KIND|x"));
        assertNull(CoopColonyWire.decode(CoopColonyWire.PREFIX + "|"));
        assertTrue(CoopColonyWire.isGovernance(CoopColonyWire.PREFIX + "|"));
    }

    @Test
    void aMessageTooLargeForTheChannelIsRefusedAtEncodeTime() {
        String tooLong = "x".repeat(CoopColonyWire.MAX_BODY_CHARS);

        assertThrows(IllegalArgumentException.class,
                () -> CoopColonyWire.encode(CoopColonyWire.Kind.REQUEST_EDIT, tooLong));
    }

    @Test
    void missingFieldsReadAsEmptyRatherThanThrowing() {
        CoopColonyWire.GovMessage decoded = CoopColonyWire.decode(
                CoopColonyWire.encode(CoopColonyWire.Kind.DEFENCE_CLAIM, "market_eos"));

        assertEquals("", decoded.field(5));
        assertEquals(-7L, decoded.longField(5, -7L));
        assertFalse(decoded.booleanField(5));
    }
}
