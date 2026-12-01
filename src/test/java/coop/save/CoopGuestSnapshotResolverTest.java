package coop.save;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The 0.4.1 guest-save regression in one place: a guest without a personal save loads the host's
 * save, asks for its own fleet with an id that is not a key in that save, and must either get
 * <em>its own</em> record (by id, then by name with the old key migrated) or nothing at all - never
 * whichever snapshot the host happened to be holding.
 */
class CoopGuestSnapshotResolverTest {

    private static final String INSTALL_ID = "install-3f9a";
    private static final String CAMPAIGN = "campaign-abc";

    @Test
    void theInstallIdIsThePrimaryKey() {
        CoopGuestSnapshot other = snapshot("id-other", "Петя", CAMPAIGN);
        CoopGuestSnapshot mine = snapshot("id-mine", "Вася", CAMPAIGN);
        Map<String, CoopGuestSnapshot> byPlayer = new LinkedHashMap<>();
        byPlayer.put("id-other", other);
        byPlayer.put("id-mine", mine);

        CoopGuestSnapshotResolver.Match match =
                CoopGuestSnapshotResolver.resolve(byPlayer, null, "id-mine", "Вася", CAMPAIGN);

        assertTrue(match.found());
        assertSame(mine, match.snapshot());
        assertEquals(CoopGuestSnapshotResolver.MatchedBy.ID, match.matchedBy());
        assertEquals("id-mine", match.key());
        assertFalse(match.legacyKey());
    }

    @Test
    void aRecordKeyedByTheOldSaveIdIsFoundByNameAndFlaggedForMigration() {
        // The pre-0.4.1 shape: the key was the player id stored in the guest's own save, which this
        // install no longer presents. The name inside the record is what still identifies it.
        CoopGuestSnapshot legacy = snapshot("save-owned-id", "Артур", CAMPAIGN);
        Map<String, CoopGuestSnapshot> byPlayer = new LinkedHashMap<>();
        byPlayer.put("save-owned-id", legacy);

        CoopGuestSnapshotResolver.Match match = CoopGuestSnapshotResolver.resolve(
                byPlayer, null, INSTALL_ID, "артур ", CAMPAIGN);

        assertTrue(match.found());
        assertSame(legacy, match.snapshot());
        assertEquals(CoopGuestSnapshotResolver.MatchedBy.NAME, match.matchedBy());
        assertEquals("save-owned-id", match.key());
        assertTrue(match.legacyKey(), "a record under another key must be migrated, not just used");
    }

    @Test
    void anotherPlayersRecordIsNeverReturned() {
        // This is the bug players reported: with one guest in the map the old "first entry" fallback
        // looked correct; with a second guest, or a snapshot left from a previous partner, it handed
        // over that person's ships and credits.
        Map<String, CoopGuestSnapshot> byPlayer = new LinkedHashMap<>();
        byPlayer.put("id-petya", snapshot("id-petya", "Петя", CAMPAIGN));

        CoopGuestSnapshotResolver.Match match = CoopGuestSnapshotResolver.resolve(
                byPlayer, null, INSTALL_ID, "Вася", CAMPAIGN);

        assertFalse(match.found());
        assertNull(match.snapshot());
        assertEquals(CoopGuestSnapshotResolver.MatchedBy.NONE, match.matchedBy());
        assertTrue(match.reason().startsWith("no-record-for-player"), match.reason());
        assertTrue(match.reason().contains(INSTALL_ID), match.reason());
    }

    @Test
    void theLegacySingleSlotIsNotAFreeForAllEither() {
        CoopGuestSnapshot someoneElse = snapshot("id-petya", "Петя", CAMPAIGN);

        CoopGuestSnapshotResolver.Match match = CoopGuestSnapshotResolver.resolve(
                null, someoneElse, INSTALL_ID, "Вася", CAMPAIGN);

        assertFalse(match.found());
        assertTrue(match.reason().startsWith("no-record-for-player"), match.reason());
    }

    @Test
    void theLegacySingleSlotIsUsedWhenTheNameMatches() {
        CoopGuestSnapshot legacy = snapshot("", "Вася", "");
        legacy.setCampaignId("");

        CoopGuestSnapshotResolver.Match match = CoopGuestSnapshotResolver.resolve(
                null, legacy, INSTALL_ID, "вася", CAMPAIGN);

        assertTrue(match.found());
        assertSame(legacy, match.snapshot());
        assertEquals(CoopGuestSnapshotResolver.MatchedBy.NAME, match.matchedBy());
        assertTrue(match.legacyKey(), "the single slot carries no key, so the record needs re-keying");
    }

    @Test
    void withoutAnyIdentityNothingCanBeAttributed() {
        Map<String, CoopGuestSnapshot> byPlayer = new LinkedHashMap<>();
        byPlayer.put(INSTALL_ID, snapshot(INSTALL_ID, "Вася", CAMPAIGN));

        CoopGuestSnapshotResolver.Match match =
                CoopGuestSnapshotResolver.resolve(byPlayer, null, "  ", "", CAMPAIGN);

        assertFalse(match.found());
        assertTrue(match.reason().startsWith("no-identity"), match.reason());
    }

    @Test
    void aSnapshotFromAnotherCampaignIsRefusedWithTheReason() {
        CoopGuestSnapshot stale = snapshot(INSTALL_ID, "Вася", "campaign-old");
        Map<String, CoopGuestSnapshot> byPlayer = new LinkedHashMap<>();
        byPlayer.put(INSTALL_ID, stale);

        CoopGuestSnapshotResolver.Match match =
                CoopGuestSnapshotResolver.resolve(byPlayer, null, INSTALL_ID, "Вася", CAMPAIGN);

        assertFalse(match.found());
        assertTrue(match.reason().startsWith("campaign-mismatch"), match.reason());
        assertTrue(match.reason().contains("campaign-old"), match.reason());
    }

    @Test
    void anUnknownCampaignOnEitherSideDoesNotRefuseALegacyRecord() {
        // Snapshots written before campaign ids existed carry none, and a save loaded outside a coop
        // campaign has none either; neither says "different campaign".
        CoopGuestSnapshot legacy = snapshot(INSTALL_ID, "Вася", "");
        Map<String, CoopGuestSnapshot> byPlayer = new LinkedHashMap<>();
        byPlayer.put(INSTALL_ID, legacy);

        assertTrue(CoopGuestSnapshotResolver.resolve(byPlayer, null, INSTALL_ID, "", "").found());
        assertTrue(CoopGuestSnapshotResolver.resolve(byPlayer, null, INSTALL_ID, "", CAMPAIGN).found());
    }

    @Test
    void aDriftedKeyIsStillOurRecordAndNeedsMigration() {
        CoopGuestSnapshot mine = snapshot(INSTALL_ID, "Вася", CAMPAIGN);
        Map<String, CoopGuestSnapshot> byPlayer = new LinkedHashMap<>();
        byPlayer.put("some-old-key", mine);

        CoopGuestSnapshotResolver.Match match =
                CoopGuestSnapshotResolver.resolve(byPlayer, null, INSTALL_ID, "Вася", CAMPAIGN);

        assertTrue(match.found());
        assertEquals(CoopGuestSnapshotResolver.MatchedBy.ID, match.matchedBy());
        assertEquals("some-old-key", match.key());
        assertTrue(match.legacyKey());
    }

    @Test
    void thePersistentDataShapeOfAHostSaveIsReadFromBothKeys() {
        CoopGuestSnapshot mine = snapshot(INSTALL_ID, "Вася", CAMPAIGN);
        CoopGuestSnapshot other = snapshot("id-petya", "Петя", CAMPAIGN);
        Map<String, Object> persistentData = new LinkedHashMap<>();
        Map<String, CoopGuestSnapshot> map = new LinkedHashMap<>();
        map.put("id-petya", other);
        map.put(INSTALL_ID, mine);
        persistentData.put(CoopGuestSnapshotStore.PERSISTENT_MAP_KEY, map);
        persistentData.put(CoopGuestSnapshotStore.PERSISTENT_KEY, other);

        CoopGuestSnapshotResolver.Match match =
                CoopGuestSnapshotResolver.resolve(persistentData, INSTALL_ID, "Вася", CAMPAIGN);

        assertTrue(match.found());
        assertSame(mine, match.snapshot());
    }

    @Test
    void theSingleKeyIsReadWhenTheMapIsAbsentOrForeign() {
        CoopGuestSnapshot mine = snapshot(INSTALL_ID, "Вася", CAMPAIGN);
        Map<String, Object> persistentData = new LinkedHashMap<>();
        persistentData.put(CoopGuestSnapshotStore.PERSISTENT_KEY, mine);

        CoopGuestSnapshotResolver.Match match =
                CoopGuestSnapshotResolver.resolve(persistentData, INSTALL_ID, "", CAMPAIGN);

        assertTrue(match.found());
        assertSame(mine, match.snapshot());
    }

    @Test
    void anUnknownShapeInPersistentDataIsAnEmptyLookupNotAFailure() {
        Map<String, Object> persistentData = new LinkedHashMap<>();
        persistentData.put(CoopGuestSnapshotStore.PERSISTENT_MAP_KEY, "not a map after all");

        CoopGuestSnapshotResolver.Match match =
                CoopGuestSnapshotResolver.resolve(persistentData, INSTALL_ID, "Вася", CAMPAIGN);

        assertFalse(match.found());
        assertNotNull(match.reason());
    }

    @Test
    void theNewestRecordWinsWhenTwoCarryTheSameName() {
        // One person, two installs: both records say "Вася", and the one from the last session is the
        // fleet to come back to.
        CoopGuestSnapshot older = snapshot("install-old", "Вася", CAMPAIGN);
        older.setCapturedAtMillis(1_000L);
        CoopGuestSnapshot newer = snapshot("install-new", "Вася", CAMPAIGN);
        newer.setCapturedAtMillis(9_000L);
        Map<String, CoopGuestSnapshot> byPlayer = new LinkedHashMap<>();
        byPlayer.put("install-old", older);
        byPlayer.put("install-new", newer);

        CoopGuestSnapshotResolver.Match match =
                CoopGuestSnapshotResolver.resolve(byPlayer, null, INSTALL_ID, "Вася", CAMPAIGN);

        assertTrue(match.found());
        assertSame(newer, match.snapshot());
        assertEquals(CoopGuestSnapshotResolver.MatchedBy.NAME, match.matchedBy());
        assertTrue(match.legacyKey());
    }

    @Test
    void aPlaceholderNameIdentifiesNobody() {
        // Two players who set no coop.playerName and have no character yet both show up as "User".
        // Matching on that would restore one of them the other's fleet.
        Map<String, CoopGuestSnapshot> byPlayer = new LinkedHashMap<>();
        byPlayer.put("id-petya", snapshot("id-petya", "User", CAMPAIGN));

        CoopGuestSnapshotResolver.Match match =
                CoopGuestSnapshotResolver.resolve(byPlayer, null, INSTALL_ID, "User", CAMPAIGN);

        assertFalse(match.found());
        assertEquals("", CoopGuestSnapshotResolver.identifyingName("user"));
        assertEquals("", CoopGuestSnapshotResolver.identifyingName(" Гость "));
        assertEquals("Вася", CoopGuestSnapshotResolver.identifyingName(" Вася "));
    }

    @Test
    void theHudLabelPrefixDoesNotHideAStoredRecord() {
        // The host sees the guest on the map as "partner Banan"; that label can also end up as the
        // configured player name. The record captured under plain "Banan" is still theirs.
        Map<String, CoopGuestSnapshot> byPlayer = new LinkedHashMap<>();
        byPlayer.put("id-old", snapshot("id-old", "Banan", CAMPAIGN));

        CoopGuestSnapshotResolver.Match match = CoopGuestSnapshotResolver.resolve(
                byPlayer, null, "", "partner Banan", CAMPAIGN);

        assertTrue(match.found());
        assertEquals(CoopGuestSnapshotResolver.MatchedBy.NAME, match.matchedBy());
        assertEquals("Banan", match.snapshot().getPlayerName());
    }

    @Test
    void anEmptyNameNeverMatchesEvenWithThePrefixStripped() {
        Map<String, CoopGuestSnapshot> byPlayer = new LinkedHashMap<>();
        byPlayer.put("id-old", snapshot("id-old", "Banan", CAMPAIGN));

        CoopGuestSnapshotResolver.Match match = CoopGuestSnapshotResolver.resolve(
                byPlayer, null, "", "partner ", CAMPAIGN);

        assertFalse(match.found());
    }

    private static CoopGuestSnapshot snapshot(String playerId, String playerName, String campaignId) {
        CoopGuestSnapshot snapshot = new CoopGuestSnapshot();
        snapshot.setPlayerId(playerId);
        snapshot.setPlayerName(playerName);
        snapshot.setCampaignId(campaignId);
        return snapshot;
    }
}
