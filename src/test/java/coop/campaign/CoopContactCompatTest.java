package coop.campaign;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The mod-presence decision is one predicate and one guard. It is pinned here because the contact
 * journal's Nexerelin story is "we ask whether it is loaded and change nothing else" — any richer
 * attempt would mean reflecting into that mod's classes.
 */
class CoopContactCompatTest {

    @Test
    void nexerelinIsDetectedByIdCaseSensitively() {
        Set<String> enabled = Set.of("nexerelin", "lw_lazylib");
        assertTrue(CoopContactCompat.isEnabled(CoopContactCompat.NEXERELIN_MOD_ID, enabled::contains));
        assertFalse(CoopContactCompat.isEnabled("Nexerelin", enabled::contains),
                "the engine's mod ids are lower case; guessing a spelling would read as absent");
    }

    @Test
    void aMissingModIsAbsentNotAnError() {
        assertFalse(CoopContactCompat.isEnabled(CoopContactCompat.NEXERELIN_MOD_ID, id -> false));
        assertFalse(CoopContactCompat.isEnabled(null, id -> true));
        assertFalse(CoopContactCompat.isEnabled(" ", id -> true));
        assertFalse(CoopContactCompat.isEnabled(CoopContactCompat.NEXERELIN_MOD_ID, null));
    }

    @Test
    void aThrowingLookupIsTreatedAsNotEnabled() {
        assertFalse(CoopContactCompat.isEnabled(CoopContactCompat.NEXERELIN_MOD_ID, id -> {
            throw new IllegalStateException("no mod manager yet");
        }));
    }

    @Test
    void theIdIsTheOneModInfoDeclares() {
        assertEquals("nexerelin", CoopContactCompat.NEXERELIN_MOD_ID);
    }
}
