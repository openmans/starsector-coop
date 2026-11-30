package coop.ui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8.2: the row that answers "where is my partner", in all four states a mirror fleet can be in.
 *
 * <p>The interesting cases are the ones that are <em>not</em> a distance: a partner in another
 * system, a partner in hyperspace with this player, and no mirror at all. Each has to say what it
 * actually knows, because a number invented for one of them is a player flying the wrong way.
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
    void noMirrorReadsAsNoData() {
        CoopUiLang.setRussian(true);

        CoopPartnerWhere where = CoopPartnerWhere.noMirror("Артур");

        assertEquals("Артур · нет данных", CoopPartnerWhere.format(where,
                CoopHudState.SEPARATOR_DOT));
        assertFalse(where.known());
        assertFalse(where.hasDistance());
    }

    @Test
    void noMirrorInEnglish() {
        assertEquals("Arthur · no data", CoopPartnerWhere.format(CoopPartnerWhere.noMirror("Arthur"),
                CoopHudState.SEPARATOR_DOT));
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

        assertEquals("Напарник · нет данных", CoopPartnerWhere.format(CoopPartnerWhere.noMirror(""),
                CoopHudState.SEPARATOR_DOT));
    }

    @Test
    void anUnknownNameFallsBackToTheWordPartnerInEnglish() {
        assertEquals("Partner · no data", CoopPartnerWhere.format(CoopPartnerWhere.noMirror(null),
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
    void noSessionDrawsNothing() {
        assertEquals("", CoopPartnerWhere.format(null, CoopHudState.SEPARATOR_DOT));
    }
}
