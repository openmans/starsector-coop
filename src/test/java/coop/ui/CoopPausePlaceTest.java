package coop.ui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8.5's location token: what travels on the wire and what each side reads back out of it. The
 * words are chosen on the reading side, so both languages are asserted from the same token.
 */
class CoopPausePlaceTest {

    @AfterEach
    void restoreRussian() {
        CoopUiLang.setRussian(true);
    }

    @Test
    void aStationRendersQuotedInBothLanguages() {
        CoopPausePlace place = CoopPausePlace.station("Кумовская верфь");
        CoopUiLang.setRussian(true);
        assertEquals("станция «Кумовская верфь»", place.label());
        CoopUiLang.setRussian(false);
        assertEquals("station \"Кумовская верфь\"", place.label());
    }

    @Test
    void aSystemIsWrittenBareAndHyperspaceIsAWord() {
        assertEquals("Al Gebbar", CoopPausePlace.system("Al Gebbar").label());
        assertEquals("гиперпространство", CoopPausePlace.hyperspace().label());
        CoopUiLang.setRussian(false);
        assertEquals("hyperspace", CoopPausePlace.hyperspace().label());
    }

    @Test
    void unknownNamesNothing() {
        assertFalse(CoopPausePlace.unknown().known());
        assertEquals("", CoopPausePlace.unknown().label());
        assertEquals("", CoopPausePlace.unknown().toWire());
        assertFalse(CoopPausePlace.unknown().namesSameAs("anything"));
    }

    @Test
    void theWireTokenRoundTripsAndKeepsAColonInTheName() {
        String[] names = {"Al Gebbar", "Jangala", "Кумовская верфь", "Market: Prime"};
        for (String name : names) {
            assertEquals(CoopPausePlace.Kind.STATION,
                    CoopPausePlace.fromWire(CoopPausePlace.station(name).toWire()).kind());
            assertEquals(name, CoopPausePlace.fromWire(CoopPausePlace.station(name).toWire()).name());
            assertEquals(name, CoopPausePlace.fromWire(CoopPausePlace.system(name).toWire()).name());
        }
        assertTrue(CoopPausePlace.fromWire("hyperspace").known());
    }

    @Test
    void aMalformedOrForeignTokenDegradesToUnknownInsteadOfThrowing() {
        assertEquals(CoopPausePlace.Kind.UNKNOWN, CoopPausePlace.fromWire(null).kind());
        assertEquals(CoopPausePlace.Kind.UNKNOWN, CoopPausePlace.fromWire("").kind());
        assertEquals(CoopPausePlace.Kind.UNKNOWN, CoopPausePlace.fromWire("   ").kind());
        assertEquals(CoopPausePlace.Kind.UNKNOWN, CoopPausePlace.fromWire("planet:Mars").kind());
        assertEquals(CoopPausePlace.Kind.UNKNOWN, CoopPausePlace.fromWire("station:").kind());
        assertEquals(CoopPausePlace.Kind.UNKNOWN, CoopPausePlace.fromWire("system:").kind());
    }

    @Test
    void aStationWithTheSameNameAsTheTargetIsRecognisedSoTheBannerDoesNotRepeatIt() {
        assertTrue(CoopPausePlace.station("Jangala").namesSameAs("Jangala"));
        assertTrue(CoopPausePlace.station("Jangala").namesSameAs("  jangala "));
        assertFalse(CoopPausePlace.station("Jangala").namesSameAs("Corvus"));
        assertFalse(CoopPausePlace.system("Jangala").namesSameAs("Jangala"),
                "only a station is a named target the reason would repeat");
        assertFalse(CoopPausePlace.station("Jangala").namesSameAs(""));
    }
}
