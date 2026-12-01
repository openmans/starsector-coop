package coop.net;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The guest-save decision the host makes at launch. The case that matters is {@code ownSave=false}:
 * a guest with no personal save loads the host's campaign save, and must never be told its own save
 * arrived (that flag is what suppresses the fleet restore downstream) nor be left with nothing and
 * no explanation.
 */
class CoopGuestSaveChoiceTest {

    @Test
    void aPersonalSaveWinsAndIsFlaggedAsOwn() {
        CoopGuestSaveChoice.Choice choice = CoopGuestSaveChoice.choose(true, true);

        assertEquals(CoopGuestSaveChoice.Kind.PERSONAL, choice.kind());
        assertTrue(choice.ownSave());
        assertTrue(choice.present());
        assertEquals("personal-save-in-host-vault", choice.reason());
    }

    @Test
    void withoutAPersonalSaveTheHostSaveIsSharedAndFlaggedAsNotOwn() {
        CoopGuestSaveChoice.Choice choice = CoopGuestSaveChoice.choose(false, true);

        assertEquals(CoopGuestSaveChoice.Kind.HOST_SHARED, choice.kind());
        assertFalse(choice.ownSave(), "ownSave=false is what arms the guest's own-fleet restore");
        assertTrue(choice.present());
        assertTrue(choice.reason().contains("no-personal-save"), choice.reason());
    }

    @Test
    void withNothingToSendTheRefusalCarriesAReason() {
        CoopGuestSaveChoice.Choice choice = CoopGuestSaveChoice.choose(false, false);

        assertEquals(CoopGuestSaveChoice.Kind.NONE, choice.kind());
        assertFalse(choice.present());
        assertFalse(choice.ownSave());
        assertTrue(choice.reason().contains("no-personal-save"), choice.reason());
        assertTrue(choice.reason().contains("no campaign save"), choice.reason());
    }
}
