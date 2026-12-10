package coop.ui;

import org.junit.jupiter.api.Test;

import java.awt.Color;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R4: the severity a feed line is posted under, and therefore whether {@code coop.feedVerbosity}
 * lets the player see it at all.
 *
 * <p>{@link CoopFeed#shouldDisplay} was already pinned, but the half that <em>chooses</em> the
 * severity of an untyped {@code CoopFeed.post(text, colour)} call was not: every surface that posts
 * a line without naming a severity goes through {@link CoopFeed#inferSeverity}, and under
 * {@code minimal} a line it calls {@code INFO} or {@code IMPORTANT} is dropped silently. A
 * disconnection notice that stopped reading as {@code CRITICAL} would therefore not be a wrong
 * colour, it would be a missing line under the very setting players pick to see fewer lines.
 *
 * <p>The rule is pure - text and colour in, a severity out - so the whole table is asserted here
 * with no sector, no options store and no GL.
 */
class CoopFeedSeverityTest {

    // ---- CRITICAL: the lines that must survive even `minimal` verbosity ------------------------

    @Test
    void aLineAboutTheLinkBeingLostOrTheSessionEndingIsCritical() {
        // The words the mod's own session/desync paths post with: a link that went away, a reject,
        // a session or a battle that ended, a mirror that drifted.
        assertEquals(CoopFeed.Severity.CRITICAL,
                CoopFeed.inferSeverity("Coop: connection lost", null));
        assertEquals(CoopFeed.Severity.CRITICAL,
                CoopFeed.inferSeverity("Coop: partner disconnected", null));
        assertEquals(CoopFeed.Severity.CRITICAL,
                CoopFeed.inferSeverity("Coop: relay refused the room", null));
        assertEquals(CoopFeed.Severity.CRITICAL,
                CoopFeed.inferSeverity("Coop: message too large for one frame", null));
        assertEquals(CoopFeed.Severity.CRITICAL,
                CoopFeed.inferSeverity("Coop: session ended", null));
        assertEquals(CoopFeed.Severity.CRITICAL,
                CoopFeed.inferSeverity("COOP-DESYNC: colonies", null));
    }

    @Test
    void theCriticalTestIsCaseInsensitive() {
        assertEquals(CoopFeed.Severity.CRITICAL,
                CoopFeed.inferSeverity("COOP: CONNECTION LOST", null));
        assertEquals(CoopFeed.Severity.CRITICAL,
                CoopFeed.inferSeverity("Coop: Disconnect", null));
    }

    @Test
    void aCriticalWordOutranksAColouredLine() {
        // Colour alone is only IMPORTANT; a line that also says the session died stays CRITICAL, or
        // the most important line of the session would be filtered by `minimal` like a decoration.
        assertEquals(CoopFeed.Severity.CRITICAL,
                CoopFeed.inferSeverity("Coop: connection lost", Color.RED));
    }

    // ---- IMPORTANT: coloured, or naming something the player acts on --------------------------

    @Test
    void anExplicitColourIsImportantEvenWithoutAKeyword() {
        assertEquals(CoopFeed.Severity.IMPORTANT,
                CoopFeed.inferSeverity("Coop: docked", Color.CYAN));
        assertEquals(CoopFeed.Severity.IMPORTANT,
                CoopFeed.inferSeverity(null, Color.WHITE),
                "a coloured post with no text still carries a colour the caller chose deliberately");
    }

    @Test
    void theDomainKeywordsAreImportantWithoutBeingCritical() {
        assertEquals(CoopFeed.Severity.IMPORTANT,
                CoopFeed.inferSeverity("Coop: battle result applied", null));
        assertEquals(CoopFeed.Severity.IMPORTANT,
                CoopFeed.inferSeverity("Coop: 12 000 credits transferred", null));
        assertEquals(CoopFeed.Severity.IMPORTANT,
                CoopFeed.inferSeverity("Coop: bounty claimed by partner", null));
        assertEquals(CoopFeed.Severity.IMPORTANT,
                CoopFeed.inferSeverity("Coop: colony queue updated", null));
        assertEquals(CoopFeed.Severity.IMPORTANT,
                CoopFeed.inferSeverity("Artur: chat message", null));
    }

    // ---- INFO: the rest, which `minimal` is allowed to hide ----------------------------------

    @Test
    void anOrdinaryLineWithNoColourAndNoKeywordIsInfo() {
        assertEquals(CoopFeed.Severity.INFO, CoopFeed.inferSeverity("Coop: joined", null));
        assertEquals(CoopFeed.Severity.INFO, CoopFeed.inferSeverity("Coop: handshake ok", null));
        assertEquals(CoopFeed.Severity.INFO, CoopFeed.inferSeverity("", null));
        assertEquals(CoopFeed.Severity.INFO, CoopFeed.inferSeverity(null, null),
                "a null line is not a critical event: the classifier never throws on one");
    }

    // ---- the composition the player actually sees --------------------------------------------

    @Test
    void underMinimalVerbosityOnlyTheInferredCriticalLinesGetThrough() {
        // This is the rule the setting promises: `minimal` = "tell me when something broke".
        // Stated as inferSeverity -> shouldDisplay, because the two are what one post() call does.
        assertTrue(CoopFeed.shouldDisplay(CoopFeed.inferSeverity("Coop: connection lost", null),
                        "minimal"),
                "a lost link must still be printed under the quietest setting");
        assertTrue(CoopFeed.shouldDisplay(CoopFeed.inferSeverity("Coop: session ended", null),
                        "minimal"));
        assertFalse(CoopFeed.shouldDisplay(CoopFeed.inferSeverity("Coop: docked", Color.CYAN),
                        "minimal"),
                "a coloured cosmetic line is exactly what `minimal` is meant to hide");
        assertFalse(CoopFeed.shouldDisplay(CoopFeed.inferSeverity("Coop: 12 000 credits transferred", null),
                        "minimal"),
                "a successful transaction is not a failure and stays out of the quiet setting");
        assertFalse(CoopFeed.shouldDisplay(CoopFeed.inferSeverity("Coop: joined", null),
                        "minimal"));
    }

    @Test
    void underImportantVerbosityTheCriticalAndImportantLinesGetThroughAndPlainOnesDoNot() {
        assertTrue(CoopFeed.shouldDisplay(CoopFeed.inferSeverity("Coop: connection lost", null),
                "important"));
        assertTrue(CoopFeed.shouldDisplay(CoopFeed.inferSeverity("Coop: colony founded", null),
                "important"));
        assertFalse(CoopFeed.shouldDisplay(CoopFeed.inferSeverity("Coop: joined", null),
                "important"));
    }

    @Test
    void underAllVerbosityTheClassifierDoesNotMatter() {
        for (CoopFeed.Severity severity : CoopFeed.Severity.values()) {
            assertTrue(CoopFeed.shouldDisplay(severity, "all"), severity.name());
        }
    }
}
