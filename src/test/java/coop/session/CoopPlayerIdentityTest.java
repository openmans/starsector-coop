package coop.session;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 0.4.1: the player id is the install's, not the save's.
 *
 * <p>The regression these pin is the shared-save one: a guest that received the host's save presents
 * the host's own id, and every per-player lookup then resolves to one person. The pure part — what
 * counts as an id — is what can be asserted without an engine; the two file calls degrade to
 * "nothing stored" when {@code Global.getSettings()} is absent, which is the unit-test environment,
 * and neither may throw.
 */
class CoopPlayerIdentityTest {

    @Test
    void aStoredIdIsTrimmed() {
        assertEquals("abc-123", CoopPlayerIdentity.sanitize("  abc-123\n"));
    }

    @Test
    void blankOrMissingReadsAsNoId() {
        assertEquals("", CoopPlayerIdentity.sanitize(null));
        assertEquals("", CoopPlayerIdentity.sanitize(""));
        assertEquals("", CoopPlayerIdentity.sanitize("   "));
    }

    @Test
    void anIdCarryingWhitespaceOrAFieldSeparatorIsRefused() {
        assertEquals("", CoopPlayerIdentity.sanitize("two words"));
        assertEquals("", CoopPlayerIdentity.sanitize("a|b"));
        assertEquals("", CoopPlayerIdentity.sanitize("line\nbreak"));
    }

    @Test
    void anOverlongStringIsNotAnId() {
        assertEquals("", CoopPlayerIdentity.sanitize("x".repeat(CoopPlayerIdentity.MAX_LENGTH + 1)));
        assertEquals("x".repeat(CoopPlayerIdentity.MAX_LENGTH),
                CoopPlayerIdentity.sanitize("x".repeat(CoopPlayerIdentity.MAX_LENGTH)));
    }

    @Test
    void aUuidSurvivesSanitizing() {
        String uuid = "07f50187-66e6-4a68-85ab-4c273476ffa3";
        assertEquals(uuid, CoopPlayerIdentity.sanitize(uuid));
    }

    @Test
    void readingAndStoringWithoutAnEngineIsHarmless() {
        // No Global.getSettings() in a unit test: both calls must degrade, never throw.
        assertEquals("", CoopPlayerIdentity.readStored());
        CoopPlayerIdentity.store("whatever-id");
        assertTrue(true);
    }
}
