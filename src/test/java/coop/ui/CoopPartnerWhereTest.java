package coop.ui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8.2: the row that answers "where is my partner", in every state a mirror fleet can be in.
 *
 * <p>The interesting cases are the ones that are <em>not</em> a distance: a partner in another
 * system, a partner in a battle this player is not in, a partner in hyperspace, and no mirror at
 * all. Each has to say what it actually knows, because a number invented for one of them is a player
 * flying the wrong way.
 *
 * <p>And the row is never blank: "нет данных" read the same for a one-second-late snapshot, for a
 * partner parked in a system this engine never mirrored, and for an economy stream that is down. The
 * tests below pin the words that separate those three.
 */
class CoopPartnerWhereTest {

    @BeforeEach
    void englishByDefault() {
        CoopUiLang.setRussian(false);
    }

    @AfterEach
    void resetLanguage() {
        CoopUiLang.resetForTests();
    }

    @Test
    void sameSystemShowsTheNameTheSystemAndTheDistance() {
        CoopPartnerWhere where = CoopPartnerWhere.at("Артур", "Al Gebbar", true, false, 1240f);

        assertEquals("Артур · Al Gebbar · 1 240 su", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_DOT));
        assertTrue(where.hasDistance());
        assertFalse(where.hasReason(), "a mirror that answered has nothing to explain");
    }

    @Test
    void englishReadsTheSameNumbers() {
        CoopPartnerWhere where = CoopPartnerWhere.at("Arthur", "Al Gebbar", true, false, 1240f);

        assertEquals("Arthur · Al Gebbar · 1 240 su", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_DOT));
    }

    @Test
    void anotherSystemShowsTheSystemAndSaysItIsAnotherOne() {
        CoopUiLang.setRussian(true);

        CoopPartnerWhere where = CoopPartnerWhere.at("Артур", "Corvus", false, false, 999f);

        assertEquals("Артур · Corvus · другая система", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_DOT));
        assertFalse(where.hasDistance(), "su in another system's map are not this player's su");
    }

    @Test
    void anotherSystemInEnglish() {
        CoopPartnerWhere where = CoopPartnerWhere.at("Arthur", "Corvus", false, false, 0f);

        assertEquals("Arthur · Corvus · other system", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_DOT));
    }

    @Test
    void aBattleIsNamedRatherThanMeasured() {
        CoopUiLang.setRussian(true);

        CoopPartnerWhere where = CoopPartnerWhere.at("Артур", "Al Gebbar", true, false, 240f, true);

        assertEquals("Артур · Al Gebbar · в бою", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_DOT));
        assertFalse(where.hasDistance(), "a fleet in a fight is not a distance worth drawing");
        assertTrue(where.known());
    }

    @Test
    void aRemoteBattleWithNoMirrorStillNamesTheSystemAndTheFight() {
        CoopUiLang.setRussian(true);

        CoopPartnerWhere where = CoopPartnerWhere.inBattleAt("Артур", "Corvus", true, false);

        assertEquals("Артур · Corvus · в бою", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_DOT));
        assertTrue(where.inBattle());
        assertFalse(where.hasDistance());
    }

    @Test
    void aRemoteBattleWithNoMirrorInEnglish() {
        CoopPartnerWhere where = CoopPartnerWhere.inBattleAt("Arthur", "Corvus", false, false);

        assertEquals("Arthur · Corvus · in battle", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_DOT));
    }

    @Test
    void aBattleInEnglish() {
        CoopPartnerWhere where = CoopPartnerWhere.at("Arthur", "Al Gebbar", true, false, 240f, true);

        assertEquals("Arthur · Al Gebbar · in battle", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_DOT));
    }

    @Test
    void noMirrorNamesTheMissingSnapshotInsteadOfNoData() {
        CoopUiLang.setRussian(true);

        CoopPartnerWhere where = CoopPartnerWhere.noMirror("Артур");

        assertEquals("Артур · флот не синхронизирован", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_DOT));
        assertFalse(where.known());
        assertFalse(where.hasDistance());
        assertTrue(where.hasReason());
    }

    @Test
    void noMirrorInEnglish() {
        assertEquals("Arthur · no fleet snapshot",
                CoopPartnerWhere.format(CoopPartnerWhere.noMirror("Arthur"),
                        CoopHudState.SEPARATOR_DOT));
    }

    @Test
    void noMirrorInAnotherSystemStillNamesTheSystemAndTheReason() {
        CoopUiLang.setRussian(true);

        CoopPartnerWhere where = CoopPartnerWhere.unsynced("Банan", "Jangala", false, false,
                CoopPartnerWhere.Missing.ECONOMY);

        // The reported row: the partner is in another system, nothing reads his fleet, and the
        // economy stream is down too - so the line says both, in the space one row has.
        assertEquals("Банan · Jangala · экономика недоступна", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_DOT));
        assertFalse(where.hasDistance(), "no mirror, so no number to draw");
        assertTrue(where.hasReason());
    }

    @Test
    void noMirrorInAnotherSystemInEnglish() {
        CoopPartnerWhere where = CoopPartnerWhere.unsynced("Banan", "Jangala", false, false,
                CoopPartnerWhere.Missing.ECONOMY);

        assertEquals("Banan · Jangala · economy unavailable", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_DOT));
    }

    @Test
    void aCurrentEconomySampleBlamesTheFleetSnapshotInstead() {
        CoopUiLang.setRussian(true);

        CoopPartnerWhere where = CoopPartnerWhere.unsynced("Артур", "Jangala", false, false,
                CoopPartnerWhere.Missing.FLEET_SNAPSHOT);

        assertEquals("Артур · Jangala · флот не синхронизирован", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_DOT));
    }

    @Test
    void noMirrorInHyperspaceSaysSoWithTheReason() {
        CoopUiLang.setRussian(true);

        CoopPartnerWhere where = CoopPartnerWhere.unsynced("Артур", "hyperspace", false, true,
                CoopPartnerWhere.Missing.FLEET_SNAPSHOT);

        assertEquals("Артур · гиперпространство · флот не синхронизирован",
                CoopPartnerWhere.format(where, CoopHudState.SEPARATOR_DOT));
    }

    @Test
    void aRowWithoutAMirrorCanNeverPrintABareNoData() {
        // The record's own invariant: "!known" with no stated reason is the bare "no data" this row
        // exists to remove, so the constructor refuses to build it.
        CoopPartnerWhere where = new CoopPartnerWhere("Артур", false, false, false, "", 0f, false,
                CoopPartnerWhere.Missing.NONE);

        assertEquals(CoopPartnerWhere.Missing.FLEET_SNAPSHOT, where.missing());
        String line = CoopPartnerWhere.format(where, CoopHudState.SEPARATOR_DOT);
        assertFalse(line.contains("нет данных"), "the bare no-data line is gone: " + line);
        assertFalse(line.contains("no data"), "the bare no-data line is gone: " + line);
    }

    @Test
    void hyperspaceIsNamedRatherThanMeasured() {
        CoopUiLang.setRussian(true);

        CoopPartnerWhere where = CoopPartnerWhere.at("Артур", "hyperspace", true, true, 500f);

        assertEquals("Артур · гиперпространство", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_DOT));
        assertFalse(where.hasDistance(), "a hyperspace location has no su across it");
    }

    @Test
    void anUnknownNameFallsBackToTheWordPartner() {
        CoopUiLang.setRussian(true);

        assertEquals("Напарник · флот не синхронизирован",
                CoopPartnerWhere.format(CoopPartnerWhere.noMirror(""),
                        CoopHudState.SEPARATOR_DOT));
    }

    @Test
    void anUnknownNameFallsBackToTheWordPartnerInEnglish() {
        assertEquals("Partner · no fleet snapshot",
                CoopPartnerWhere.format(CoopPartnerWhere.noMirror(null),
                        CoopHudState.SEPARATOR_DOT));
    }

    @Test
    void anUnnameableSystemReadsAsUnknown() {
        CoopUiLang.setRussian(true);

        CoopPartnerWhere where = CoopPartnerWhere.at("Артур", "  ", true, false, 40f);

        assertEquals("Артур · неизвестная система · 40 su", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_DOT));
    }

    @Test
    void theSeparatorFollowsTheHudFont() {
        CoopPartnerWhere where = CoopPartnerWhere.at("Артур", "Al Gebbar", true, false, 12f);

        assertEquals("Артур | Al Gebbar | 12 su", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_PIPE));
        assertEquals("Артур · Al Gebbar · 12 su", CoopPartnerWhere.format(where, null),
                "a null separator is the middle dot, not a crash");
    }

    @Test
    void theReasonFollowsTheSeparatorToo() {
        CoopUiLang.setRussian(true);

        CoopPartnerWhere where = CoopPartnerWhere.unsynced("Артур", "Jangala", false, false,
                CoopPartnerWhere.Missing.ECONOMY);

        assertEquals("Артур | Jangala | экономика недоступна", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_PIPE));
    }

    @Test
    void noSessionDrawsNothing() {
        assertEquals("", CoopPartnerWhere.format(null, CoopHudState.SEPARATOR_DOT));
    }
}
