package coop.sandbox;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R11.2: the catalog is what connects the saved-fit list to the panel's variant picker. These tests
 * run without a game: with no settings the stock lists are empty, which isolates the saved merge.
 */
class CoopSandboxCatalogSavedTest {

    @Test
    void aSavedFitShowsUpInTheHullsVariantListAsASavedChoice() {
        CoopSandboxCatalog catalog = new CoopSandboxCatalog();
        CoopSandboxFit fit = CoopSandboxFit.empty().withWeapon("WS1", "autocannon");
        CoopSandboxSavedFits.Saved saved = catalog.saveFit("wolf", "Knife", fit);
        assertNotNull(saved);

        List<CoopSandboxVariants.Choice> choices = catalog.variants("wolf");
        CoopSandboxVariants.Choice found = null;
        for (CoopSandboxVariants.Choice choice : choices) {
            if (choice.variantId().equals(saved.id())) {
                found = choice;
            }
        }
        assertNotNull(found, "the saved fit is not in the picker: " + choices);
        assertEquals("Knife", found.label());
        assertEquals(CoopSandboxVariants.Kind.SAVED, found.kind());
        assertTrue(found.rowLabel().contains("(saved)"));
        assertTrue(catalog.isSavedChoice(saved.id()));
    }

    @Test
    void savingAgainRefreshesTheCachedPickerListAndTheFitIsFindable() {
        CoopSandboxCatalog catalog = new CoopSandboxCatalog();
        CoopSandboxFit fit = CoopSandboxFit.empty().withWeapon("WS1", "autocannon");
        CoopSandboxSavedFits.Saved first = catalog.saveFit("wolf", "Knife", fit);
        assertEquals(1, countSaved(catalog.variants("wolf")));

        CoopSandboxSavedFits.Saved second = catalog.saveFit("wolf", "Knife", fit);
        assertEquals("Knife 2", second.name());
        assertEquals(2, countSaved(catalog.variants("wolf")));
        assertEquals("autocannon", catalog.savedFit("wolf", first.id()).weaponOf("WS1"));
        assertEquals("autocannon",
                catalog.fitForChoice("wolf", first.id()).weaponOf("WS1"));
        assertTrue(catalog.fitForChoice("wolf", "no_such_variant").isEmpty());
    }

    private static int countSaved(List<CoopSandboxVariants.Choice> choices) {
        int count = 0;
        for (CoopSandboxVariants.Choice choice : choices) {
            if (choice.kind() == CoopSandboxVariants.Kind.SAVED) {
                count++;
            }
        }
        return count;
    }
}
