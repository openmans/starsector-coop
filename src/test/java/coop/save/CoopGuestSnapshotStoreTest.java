package coop.save;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoopGuestSnapshotStoreTest {

    @AfterEach
    void clearStore() {
        CoopGuestSnapshotStore.clear();
    }

    @Test
    void theLatestPublishedSnapshotIsTheOneWritten() {
        CoopGuestSnapshot first = named("first");
        CoopGuestSnapshot second = named("second");
        Map<String, Object> persistentData = new HashMap<>();

        CoopGuestSnapshotStore.publish(first);
        CoopGuestSnapshotStore.publish(second);

        assertTrue(CoopGuestSnapshotStore.writeInto(persistentData));
        assertSame(second, persistentData.get(CoopGuestSnapshotStore.PERSISTENT_KEY));
    }

    @Test
    void withoutASnapshotTheExistingSaveEntryIsLeftAlone() {
        // An older snapshot from a previous session beats none at all: this is recovery material, and
        // a host that saves before the guest connects must not wipe what the last session left.
        CoopGuestSnapshot previousSession = named("previous");
        Map<String, Object> persistentData = new HashMap<>();
        persistentData.put(CoopGuestSnapshotStore.PERSISTENT_KEY, previousSession);

        assertFalse(CoopGuestSnapshotStore.writeInto(persistentData));

        assertSame(previousSession, persistentData.get(CoopGuestSnapshotStore.PERSISTENT_KEY));
    }

    @Test
    void clearDropsTheHeldSnapshotOnly() {
        CoopGuestSnapshot snapshot = named("held");
        Map<String, Object> persistentData = new HashMap<>();
        CoopGuestSnapshotStore.publish(snapshot);
        CoopGuestSnapshotStore.writeInto(persistentData);

        CoopGuestSnapshotStore.clear();

        assertNull(CoopGuestSnapshotStore.latest());
        // The copy already written into a save is untouched: clearing it would throw away the only one.
        assertSame(snapshot, persistentData.get(CoopGuestSnapshotStore.PERSISTENT_KEY));
    }

    @Test
    void theDocumentedKeyIsPinned() {
        // README_DEV.md documents this key as deliberately write-only; renaming it silently would
        // strand every existing host save's recovery material.
        assertEquals("coop.guestFleetSnapshot", CoopGuestSnapshotStore.PERSISTENT_KEY);
    }

    @Test
    void findForRestoreMatchesTheInstallId() {
        CoopGuestSnapshot mine = snapshot("install-me", "Вася", "campaign-1");
        CoopGuestSnapshotStore.publish("other-guest", snapshot("install-other", "Петя", "campaign-1"));
        CoopGuestSnapshotStore.publish(mine);

        CoopGuestSnapshotResolver.Match match =
                CoopGuestSnapshotStore.findForRestore("install-me", "Вася", "campaign-1");

        assertTrue(match.found());
        assertSame(mine, match.snapshot());
        assertEquals(CoopGuestSnapshotResolver.MatchedBy.ID, match.matchedBy());
    }

    @Test
    void findForRestoreRefusesAnotherGuestsSnapshotInsteadOfFallingBackToLatest() {
        // The regression guard: the old findForRestore answered `latest` when the id missed, which is
        // exactly the guest-without-a-personal-save case, so a second guest was handed the first one's
        // fleet without a word anywhere.
        CoopGuestSnapshotStore.publish("install-first", snapshot("install-first", "Петя", "campaign-1"));

        CoopGuestSnapshotResolver.Match match =
                CoopGuestSnapshotStore.findForRestore("install-new", "Вася", "campaign-1");

        assertFalse(match.found());
        assertTrue(match.reason().startsWith("no-record-for-player"), match.reason());
    }

    @Test
    void aRecordUnderALegacyKeyIsFoundByNameAndCanBeMigratedOntoTheInstallId() {
        CoopGuestSnapshot legacy = snapshot("old-save-id", "Артур", "campaign-1");
        CoopGuestSnapshotStore.publish("old-save-id", legacy);

        CoopGuestSnapshotResolver.Match legacyMatch =
                CoopGuestSnapshotStore.findForRestore("install-artur", "Артур", "campaign-1");
        assertTrue(legacyMatch.found());
        assertTrue(legacyMatch.legacyKey());

        // What CoopModPlugin does with a legacy match: re-key it, so the next host save writes it
        // under the id this build looks for.
        CoopGuestSnapshotStore.publish("install-artur", legacyMatch.snapshot());

        CoopGuestSnapshotResolver.Match migrated =
                CoopGuestSnapshotStore.findForRestore("install-artur", "Артур", "campaign-1");
        assertTrue(migrated.found());
        assertEquals(CoopGuestSnapshotResolver.MatchedBy.ID, migrated.matchedBy());
        assertFalse(migrated.legacyKey());
        // The old record is kept: a snapshot is recovery material, and dropping it would be the one
        // irreversible thing this path could do.
        assertSame(legacy, CoopGuestSnapshotStore.all().get("old-save-id"));
    }

    private static CoopGuestSnapshot snapshot(String playerId, String playerName, String campaignId) {
        CoopGuestSnapshot snapshot = new CoopGuestSnapshot();
        snapshot.setPlayerId(playerId);
        snapshot.setPlayerName(playerName);
        snapshot.setCampaignId(campaignId);
        return snapshot;
    }

    private static CoopGuestSnapshot named(String playerName) {
        CoopGuestSnapshot snapshot = new CoopGuestSnapshot();
        snapshot.setPlayerName(playerName);
        return snapshot;
    }
}
