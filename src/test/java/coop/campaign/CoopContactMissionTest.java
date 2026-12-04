package coop.campaign;

import coop.net.CoopMessages;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wire-format pin for the contact-mission journal: a record must survive the delimited encoding
 * byte-for-byte (including hostile characters in player-facing text), sets must be counted and
 * strict, and the message factories must carry the same bytes through the JSON envelope.
 */
class CoopContactMissionTest {

    private static CoopContactMission record(String missionId) {
        return new CoopContactMission(missionId, "player-host", "Artur",
                "person-1", "Santiago Oritz", "hegemony", "PRIORITY", "jangala",
                "Urgent delivery to Jangala", CoopContactMission.State.ACCEPTED,
                45000, 600, 12L, 1000L, "Deliver 120 units of supplies.");
    }

    @Test
    void roundTripsEveryFieldWithHostileText() {
        CoopContactMission original = new CoopContactMission("mission|1", "player-host",
                "Artur | the Bold", "person\\1", "Santiago Oritz", "hegemony", "PRIORITY",
                "jangala", "Line one\nline two | pipe", CoopContactMission.State.COMPLETED,
                1234567, 900, 0L, 42L, "Stage | text\nwith a break");
        CoopContactMission decoded = CoopContactMission.decode(original.encode());

        assertEquals(original, decoded);
        assertEquals("mission|1", decoded.missionId());
        assertEquals("Line one\nline two | pipe", decoded.title());
        assertEquals("Stage | text\nwith a break", decoded.stage());
    }

    @Test
    void setEncodingIsCountedAndRoundTripsInOrder() {
        List<CoopContactMission> records = List.of(record("b"), record("a"), record("c"));
        List<CoopContactMission> decoded = CoopContactMission.decodeSet(
                CoopContactMission.encodeSet(records));

        assertEquals(records, decoded);
        assertEquals("b", decoded.get(0).missionId());
    }

    @Test
    void emptySetRoundTripsToEmptyList() {
        assertEquals(List.of(), CoopContactMission.decodeSet(
                CoopContactMission.encodeSet(List.of())));
        assertEquals(List.of(), CoopContactMission.decodeSet("0"));
    }

    @Test
    void decodeRejectsAWrongFieldCountInsteadOfShiftingFields() {
        String encoded = record("m1").encode();
        String truncated = encoded.substring(0, encoded.lastIndexOf('|'));
        assertThrows(IllegalArgumentException.class, () -> CoopContactMission.decode(truncated));
        assertThrows(IllegalArgumentException.class,
                () -> CoopContactMission.decode(encoded + "|extra"));
    }

    @Test
    void setDecodeRejectsADeclaredCountItCannotSatisfy() {
        assertThrows(IllegalArgumentException.class,
                () -> CoopContactMission.decodeSet("2\n" + record("m1").encode()));
        assertThrows(IllegalArgumentException.class,
                () -> CoopContactMission.decodeSet("-1"));
    }

    @Test
    void identityAndOwnerAreRequired() {
        assertThrows(IllegalArgumentException.class, () -> new CoopContactMission(
                " ", "player-host", "", "", "", "", "", "", "", CoopContactMission.State.ACCEPTED,
                0, 0, 1L, 1L, ""));
        assertThrows(IllegalArgumentException.class, () -> new CoopContactMission(
                "m1", "", "", "", "", "", "", "", "", CoopContactMission.State.ACCEPTED,
                0, 0, 1L, 1L, ""));
        assertThrows(NullPointerException.class, () -> new CoopContactMission(
                "m1", "p", "", "", "", "", "", "", "", null, 0, 0, 1L, 1L, ""));
    }

    @Test
    void negativeMoneyAndUnknownDeadlinesCannotBeSmuggledIn() {
        CoopContactMission record = new CoopContactMission("m1", "p", "", "", "", "", "", "",
                "", CoopContactMission.State.ACCEPTED, -500, -20, -99L, 1L, "");

        assertEquals(0, record.credits());
        assertEquals(0, record.xp());
        assertEquals(CoopContactMission.UNKNOWN_DEADLINE, record.deadlineDays());
        assertFalse(record.hasKnownDeadline());
        assertEquals(1L, record.revision());
    }

    @Test
    void sameContentIgnoresRevisionAndSeesEverythingElse() {
        CoopContactMission first = record("m1");
        CoopContactMission sameDifferentRevision = first.withRevision(9999L);
        assertTrue(first.sameContent(sameDifferentRevision));

        CoopContactMission completed = new CoopContactMission(first.missionId(),
                first.ownerPlayerId(), first.ownerName(), first.contactId(), first.contactName(),
                first.contactFactionId(), first.contactState(), first.marketId(), first.title(),
                CoopContactMission.State.COMPLETED, first.credits(), first.xp(),
                first.deadlineDays(), first.revision(), first.stage());
        assertFalse(first.sameContent(completed));
        assertNotEquals(first, sameDifferentRevision);
    }

    @Test
    void factoryMessagesCarryTheEncodedBytesThroughTheEnvelope() {
        CoopContactMission original = record("mission|1");
        CoopMessages.Message single = CoopMessages.contactMission("session-a", 7L, 70L,
                original.encode());
        assertEquals(CoopMessages.Type.CONTACT_MISSION, single.type());
        assertEquals(original, CoopContactMission.decode(
                CoopMessages.payload(single).requiredString("record")));

        String set = CoopContactMission.encodeSet(List.of(original));
        CoopMessages.Message snapshot = CoopMessages.contactSync("session-a", 8L, 80L,
                "player-host", set);
        assertEquals(CoopMessages.Type.CONTACT_SYNC, snapshot.type());
        assertEquals("player-host", CoopMessages.payload(snapshot).requiredString("owner"));
        assertEquals(List.of(original), CoopContactMission.decodeSet(
                CoopMessages.payload(snapshot).requiredString("missions")));
    }

    @Test
    void factoriesRefuseAnEmptyRecordOrOwner() {
        assertThrows(IllegalArgumentException.class,
                () -> CoopMessages.contactMission("s", 1L, 1L, " "));
        assertThrows(IllegalArgumentException.class,
                () -> CoopMessages.contactSync("s", 1L, 1L, " ", "0"));
    }
}
