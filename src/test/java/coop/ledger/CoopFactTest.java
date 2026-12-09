package coop.ledger;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CoopFactTest {

    @Test
    void normalizesMissingCellAndPayload() {
        CoopFact fact = new CoopFact(" f1 ", CoopFactKind.PLANET_CAPTURED, 7L, 100L, null, null);

        assertEquals("f1", fact.id());
        assertEquals("", fact.cellKey());
        assertEquals("", fact.payload());
    }

    @Test
    void idAndKindAreRequired() {
        assertThrows(IllegalArgumentException.class,
                () -> new CoopFact(" ", CoopFactKind.KILL_CREDIT, 1L, 1L, "", ""));
        assertThrows(IllegalArgumentException.class,
                () -> new CoopFact(null, CoopFactKind.KILL_CREDIT, 1L, 1L, "", ""));
        assertThrows(IllegalArgumentException.class,
                () -> new CoopFact("f1", null, 1L, 1L, "", ""));
    }

    @Test
    void negativeSequenceIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new CoopFact("f1", CoopFactKind.KILL_CREDIT, -1L, 1L, "", ""));
    }

    @Test
    void negativeTimeIsClampedToZero() {
        CoopFact fact = new CoopFact("f1", CoopFactKind.KILL_CREDIT, 0L, -500L, "", "");

        assertEquals(0L, fact.atHostMillis());
    }

    @Test
    void ofBuildsANoBodyFact() {
        CoopFact fact = CoopFact.of("f1", CoopFactKind.STORY_CHECKPOINT, 3L, 50L);

        assertEquals("", fact.cellKey());
        assertEquals("", fact.payload());
    }
}
