package coop.ui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R6.4: the pure half of "show the partner's fleet as native cards" — which mirror a press picks and
 * the two lines the card carries.
 *
 * <p>The card itself is the engine's {@code showFleetInfo}; nothing here needs an engine, which is
 * the point: the selection rules (one mirror, several, none, another system) are exactly the cases a
 * two-machine smoke run cannot enumerate.
 */
class CoopPartnerFleetCardsTest {

    @BeforeEach
    void englishByDefault() {
        CoopUiLang.setRussian(false);
    }

    @AfterEach
    void resetLanguage() {
        CoopUiLang.resetForTests();
    }

    private static CoopPartnerFleetCards.Candidate candidate(String id, String name, Object fleet,
                                                            int members, String system, float x, float y,
                                                            boolean here) {
        return new CoopPartnerFleetCards.Candidate(id, name, fleet, members, system, x, y, here);
    }

    @Test
    void noCandidatesMeansNothingToOpen() {
        assertNull(CoopPartnerFleetCards.pick(null, "guest-a"));
        assertNull(CoopPartnerFleetCards.pick(List.of(), "guest-a"));
    }

    @Test
    void aSingleUsableMirrorIsTheOne() {
        CoopPartnerFleetCards.Candidate only =
                candidate("guest-a", "Ayo", "fleet-a", 6, "Corvus", 120f, -30f, true);

        assertSame(only, CoopPartnerFleetCards.pick(List.of(only), "host-1"));
        assertEquals("guest-a/6/here", CoopPartnerFleetCards.describe(only));
    }

    @Test
    void theSessionsPartnerWinsOverAnotherGuestInTheSameSystem() {
        CoopPartnerFleetCards.Candidate first =
                candidate("guest-a", "Ayo", "fleet-a", 6, "Corvus", 0f, 0f, true);
        CoopPartnerFleetCards.Candidate second =
                candidate("guest-b", "Bex", "fleet-b", 3, "Corvus", 10f, 10f, true);

        assertSame(second, CoopPartnerFleetCards.pick(List.of(first, second), "guest-b"),
                "the remote partner is preferred, not merely the first connected guest");
        assertSame(first, CoopPartnerFleetCards.pick(List.of(first, second), "someone-else"),
                "an unknown preference falls back to the first usable row, deterministically");
        assertSame(first, CoopPartnerFleetCards.pick(List.of(first, second), "  "));
    }

    @Test
    void aMirrorInAnotherSystemOrWithoutShipsIsNotOffered() {
        CoopPartnerFleetCards.Candidate elsewhere =
                candidate("guest-a", "Ayo", "fleet-a", 6, "Jangala", 0f, 0f, false);
        CoopPartnerFleetCards.Candidate empty =
                candidate("guest-b", "Bex", "fleet-b", 0, "Corvus", 0f, 0f, true);
        CoopPartnerFleetCards.Candidate noHandle =
                candidate("guest-c", "Cid", null, 4, "Corvus", 0f, 0f, true);
        CoopPartnerFleetCards.Candidate real =
                candidate("guest-d", "Dee", "fleet-d", 2, "Corvus", 0f, 0f, true);

        assertNull(CoopPartnerFleetCards.pick(List.of(elsewhere, empty, noHandle), "guest-a"));
        assertSame(real, CoopPartnerFleetCards.pick(List.of(elsewhere, empty, noHandle, real),
                "guest-a"));
    }

    @Test
    void theCaptionNamesThePartnerShipCountSystemAndPosition() {
        CoopPartnerFleetCards.Candidate mirror =
                candidate("guest-a", "Ayo", "fleet-a", 12, "Corvus", 1249.6f, -340.2f, true);

        assertEquals("12 ships · Corvus · (1250, -340)", CoopPartnerFleetCards.caption(mirror));
        assertEquals("Ayo", CoopPartnerFleetCards.title(mirror));
        assertEquals("", CoopPartnerFleetCards.caption(null));

        CoopUiLang.setRussian(true);
        assertEquals("Кораблей: 12 · Corvus · (1250, -340)",
                CoopPartnerFleetCards.caption(mirror));
        assertEquals("Флот напарника", CoopPartnerFleetCards.title(null));
    }

    @Test
    void aMissingSystemNameIsNamedHonestly() {
        CoopPartnerFleetCards.Candidate mirror =
                candidate("guest-a", "", null, 4, "  ", 0f, 0f, true);

        assertTrue(CoopPartnerFleetCards.caption(mirror).contains("unknown system"),
                CoopPartnerFleetCards.caption(mirror));
        assertEquals("Partner's fleet", CoopPartnerFleetCards.title(mirror));

        CoopUiLang.setRussian(true);
        assertTrue(CoopPartnerFleetCards.caption(mirror).contains("неизвестная система"));
    }

    @Test
    void theEmptyStateLineIsTheOneTheFeedAndThePageShow() {
        assertEquals("Your partner's fleet is not in this system right now.",
                CoopPartnerFleetCards.noFleetLine());
        CoopUiLang.setRussian(true);
        assertEquals("Флот напарника сейчас не в этой системе.",
                CoopPartnerFleetCards.noFleetLine());
    }

    @Test
    void aCandidateNeverCarriesNullsIntoTemplateCode() {
        CoopPartnerFleetCards.Candidate bare =
                new CoopPartnerFleetCards.Candidate(null, null, null, -5, null, 0f, 0f, false);

        assertEquals("", bare.playerId());
        assertEquals("", bare.partnerName());
        assertEquals("", bare.systemName());
        assertEquals(0, bare.memberCount());
        assertFalse(bare.isUsable());
        assertEquals("0 ships · unknown system · (0, 0)", CoopPartnerFleetCards.caption(bare));
    }
}
