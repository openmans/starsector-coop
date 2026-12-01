package coop.save;

import coop.ambient.CoopGuestVaultIndex;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which vault ZIP belongs to a guest. The case that matters is the 2026-12-01 report: the host held
 * {@code coop_vault/banan.zip} while the guest announced a different nickname, the lookup missed and
 * the guest was served the host's own save. These tests pin the candidate order and the refusal to
 * guess when a candidate matches more than one file.
 */
class CoopGuestVaultIndexTest {

    private static final List<String> VAULT = List.of("banan", "denis", "artur");

    @Test
    void anExactNameWins() {
        CoopGuestVaultIndex.Pick pick = CoopGuestVaultIndex.resolve(VAULT, "Banan");

        assertTrue(pick.found());
        assertEquals("banan", pick.key());
        assertEquals("exact-name", pick.matchedBy());
    }

    @Test
    void theLobbyNicknameIsTriedAfterTheDisplayName() {
        CoopGuestVaultIndex.Pick pick =
                CoopGuestVaultIndex.resolve(VAULT, "Весть", "Banan");

        assertTrue(pick.found());
        assertEquals("banan", pick.key());
        assertEquals("Banan", pick.matchedName());
    }

    @Test
    void theHudLabelPrefixIsStripped() {
        CoopGuestVaultIndex.Pick pick =
                CoopGuestVaultIndex.resolve(VAULT, "partner Banan");

        assertTrue(pick.found());
        assertEquals("banan", pick.key());
        assertEquals("stripped-name", pick.matchedBy());
    }

    @Test
    void spacesAndPunctuationFoldToTheVaultKey() {
        CoopGuestVaultIndex.Pick pick =
                CoopGuestVaultIndex.resolve(List.of("big_banan"), "Big  Banan!");

        assertTrue(pick.found());
        assertEquals("big_banan", pick.key());
        assertEquals("vault-key", pick.matchedBy());
    }

    @Test
    void anInstallIdIsAValidKey() {
        CoopGuestVaultIndex.Pick pick = CoopGuestVaultIndex.resolve(
                List.of("66dd2444-c0ff-4c2e-8b1d-1d8db6490740", "banan"),
                "66dd2444-c0ff-4c2e-8b1d-1d8db6490740");

        assertTrue(pick.found());
        assertEquals("66dd2444-c0ff-4c2e-8b1d-1d8db6490740", pick.key());
    }

    @Test
    void anAmbiguousKeyIsRefusedRatherThanGuessed() {
        CoopGuestVaultIndex.Pick pick =
                CoopGuestVaultIndex.resolve(List.of("banan", "banan_", "denis"), "banan!");

        assertFalse(pick.found(), "two files fold to one key - neither may be served");
        assertTrue(pick.reason().contains("ambiguous-vault-name"), pick.reason());
    }

    @Test
    void noCandidateNameMeansNoLookup() {
        CoopGuestVaultIndex.Pick pick = CoopGuestVaultIndex.resolve(VAULT, "", null, "   ");

        assertFalse(pick.found());
        assertTrue(pick.reason().contains("no-identity"), pick.reason());
    }

    @Test
    void anEmptyVaultSaysSo() {
        CoopGuestVaultIndex.Pick pick = CoopGuestVaultIndex.resolve(List.of(), "Banan");

        assertFalse(pick.found());
        assertTrue(pick.reason().contains("vault-empty"), pick.reason());
    }

    @Test
    void theCandidateSummaryNamesWhatWasTried() {
        CoopGuestVaultIndex.Pick pick = CoopGuestVaultIndex.resolve(VAULT, "Весть", "partner Banan");

        assertTrue(pick.found());
        String summary = pick.candidateSummary();
        assertTrue(summary.contains("name:Весть"), summary);
        assertTrue(summary.contains("name:partner Banan"), summary);
        assertTrue(summary.contains("stripped:Banan"), summary);
        assertTrue(summary.contains("key:весть"), summary);
    }

    @Test
    void sanitizeKeyKeepsLatinAndCyrillicAndFoldsTheRest() {
        assertEquals("banan", CoopGuestVaultIndex.sanitizeKey("  BaNaN  "));
        assertEquals("банан", CoopGuestVaultIndex.sanitizeKey("Банан"));
        assertEquals("big_banan", CoopGuestVaultIndex.sanitizeKey("Big  Banan!"));
        assertEquals("guest", CoopGuestVaultIndex.sanitizeKey("!!!"));
        assertEquals("a-b_c", CoopGuestVaultIndex.sanitizeKey("a-b c"));
    }
}
