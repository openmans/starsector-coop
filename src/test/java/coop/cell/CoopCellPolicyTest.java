package coop.cell;

import org.junit.jupiter.api.Test;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0: the classification is a contract. The table below is written out independently of the enum, so
 * a constant that is re-scoped (or a new constant that is added without a scope) fails here instead
 * of quietly changing what gets replicated.
 */
class CoopCellPolicyTest {

    private static final CoopCellPolicy.Scope GLOBAL = CoopCellPolicy.Scope.GLOBAL;
    private static final CoopCellPolicy.Scope INTEREST = CoopCellPolicy.Scope.INTEREST;
    private static final CoopCellPolicy.Scope LOCAL = CoopCellPolicy.Scope.LOCAL;

    /** The R13 table from docs/ROADMAP_V2.md, written by hand: owner of each class of state. */
    private static final Map<CoopCellPolicy.Kind, CoopCellPolicy.Scope> TABLE =
            new EnumMap<>(CoopCellPolicy.Kind.class);

    static {
        TABLE.put(CoopCellPolicy.Kind.FACTION_RELATIONS, GLOBAL);
        TABLE.put(CoopCellPolicy.Kind.PLANET_CAPTURE, GLOBAL);
        TABLE.put(CoopCellPolicy.Kind.PLAYER_BUILDING, GLOBAL);
        TABLE.put(CoopCellPolicy.Kind.STORY_CHECKPOINT, GLOBAL);
        TABLE.put(CoopCellPolicy.Kind.MISSION_STATUS, GLOBAL);
        TABLE.put(CoopCellPolicy.Kind.COLONY_CHANGE, GLOBAL);
        TABLE.put(CoopCellPolicy.Kind.PLAYER_DEATH, GLOBAL);

        TABLE.put(CoopCellPolicy.Kind.NPC_FLEETS, INTEREST);
        TABLE.put(CoopCellPolicy.Kind.WRECKS, INTEREST);
        TABLE.put(CoopCellPolicy.Kind.SALVAGE, INTEREST);
        TABLE.put(CoopCellPolicy.Kind.ANOMALY, INTEREST);
        TABLE.put(CoopCellPolicy.Kind.WEATHER, INTEREST);
        TABLE.put(CoopCellPolicy.Kind.ENCOUNTER, INTEREST);
        TABLE.put(CoopCellPolicy.Kind.COMBAT_STATE, INTEREST);

        TABLE.put(CoopCellPolicy.Kind.OWN_FLEET, LOCAL);
        TABLE.put(CoopCellPolicy.Kind.OWN_CARGO, LOCAL);
        TABLE.put(CoopCellPolicy.Kind.OWN_FIT, LOCAL);
        TABLE.put(CoopCellPolicy.Kind.OWN_SCREEN, LOCAL);
        TABLE.put(CoopCellPolicy.Kind.OWN_PAUSE, LOCAL);
        TABLE.put(CoopCellPolicy.Kind.OWN_CAMERA, LOCAL);
    }

    private static Set<CoopCellPolicy.Kind> kindsIn(CoopCellPolicy.Scope scope) {
        Set<CoopCellPolicy.Kind> kinds = EnumSet.noneOf(CoopCellPolicy.Kind.class);
        for (CoopCellPolicy.Kind kind : CoopCellPolicy.Kind.values()) {
            if (CoopCellPolicy.scopeOf(kind) == scope) {
                kinds.add(kind);
            }
        }
        return kinds;
    }

    @Test
    void everyKindHasTheDocumentedScope() {
        assertEquals(TABLE.keySet(), EnumSet.allOf(CoopCellPolicy.Kind.class),
                "a kind was added or removed without classifying it in this table first");
        for (CoopCellPolicy.Kind kind : CoopCellPolicy.Kind.values()) {
            assertEquals(TABLE.get(kind), CoopCellPolicy.scopeOf(kind),
                    kind + " is classified as " + CoopCellPolicy.scopeOf(kind)
                            + " but the R13 table says " + TABLE.get(kind));
        }
    }

    @Test
    void theThreeScopesHoldTheDocumentedCounts() {
        assertEquals(7, kindsIn(GLOBAL).size(), "global ledger facts");
        assertEquals(7, kindsIn(INTEREST).size(), "per-cell state");
        assertEquals(6, kindsIn(LOCAL).size(), "own-machine state");
        assertEquals(CoopCellPolicy.Kind.values().length,
                kindsIn(GLOBAL).size() + kindsIn(INTEREST).size() + kindsIn(LOCAL).size(),
                "every constant is in exactly one scope");
    }

    @Test
    void localKindsNeverTravel() {
        assertEquals(EnumSet.of(
                        CoopCellPolicy.Kind.OWN_FLEET,
                        CoopCellPolicy.Kind.OWN_CARGO,
                        CoopCellPolicy.Kind.OWN_FIT,
                        CoopCellPolicy.Kind.OWN_SCREEN,
                        CoopCellPolicy.Kind.OWN_PAUSE,
                        CoopCellPolicy.Kind.OWN_CAMERA),
                kindsIn(LOCAL),
                "the R13 'LOCAL (never)' list: own fleet, cargo, fits, screens, pause, camera");
        for (CoopCellPolicy.Kind kind : kindsIn(LOCAL)) {
            assertFalse(CoopCellPolicy.travelsOverWire(kind),
                    kind + " must never leave the machine");
        }
    }

    @Test
    void globalAndInterestKindsTravel() {
        for (CoopCellPolicy.Kind kind : CoopCellPolicy.Kind.values()) {
            if (CoopCellPolicy.scopeOf(kind) == LOCAL) {
                continue;
            }
            assertTrue(CoopCellPolicy.travelsOverWire(kind),
                    kind + " is shared state and must be allowed to cross the wire");
        }
    }

    @Test
    void theKindsNameTheirOwnScope() {
        for (CoopCellPolicy.Kind kind : CoopCellPolicy.Kind.values()) {
            assertSame(TABLE.get(kind), kind.scope(),
                    "the constant carries its own scope, so nothing can be left unclassified");
        }
    }

    @Test
    void nullIsNotAKind() {
        assertThrows(NullPointerException.class, () -> CoopCellPolicy.scopeOf(null),
                "a caller with no kind has a bug; a silent answer would hide it");
        assertThrows(NullPointerException.class, () -> CoopCellPolicy.travelsOverWire(null));
    }
}
