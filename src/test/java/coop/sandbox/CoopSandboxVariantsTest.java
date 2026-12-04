package coop.sandbox;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11: stock variants, saved variants and the empty hull, in that order. */
class CoopSandboxVariantsTest {

    @Test
    void theOrderIsStockThenSavedThenEmpty() {
        List<CoopSandboxVariants.Choice> choices = CoopSandboxVariants.build("wolf",
                List.of("wolf_Standard", "wolf_Assault"), List.of("wolf_MyFit"), "wolf_empty");
        assertEquals(List.of("wolf_Standard", "wolf_Assault", "wolf_MyFit", "wolf_empty"),
                choices.stream().map(CoopSandboxVariants.Choice::variantId).toList());
        assertEquals(CoopSandboxVariants.Kind.DEFAULT, choices.get(0).kind());
        assertEquals(CoopSandboxVariants.Kind.SAVED, choices.get(2).kind());
        assertEquals(CoopSandboxVariants.Kind.EMPTY, choices.get(3).kind());
    }

    @Test
    void aSavedVariantThatStartedAsAStockOneIsListedOnceAndAsSaved() {
        List<CoopSandboxVariants.Choice> choices = CoopSandboxVariants.build("wolf",
                List.of("wolf_Standard"), List.of("wolf_Standard"), "wolf_empty");
        assertEquals(2, choices.size());
        assertEquals(CoopSandboxVariants.Kind.SAVED, choices.get(0).kind());
    }

    @Test
    void labelsDropTheHullPrefixAndSpaceTheRest() {
        assertEquals("Standard", CoopSandboxVariants.labelFor("wolf", "wolf_Standard",
                CoopSandboxVariants.Kind.DEFAULT));
        assertEquals("My Fit", CoopSandboxVariants.labelFor("wolf", "wolf_My_Fit",
                CoopSandboxVariants.Kind.DEFAULT));
        assertEquals("Empty hull", CoopSandboxVariants.labelFor("wolf", "wolf_empty",
                CoopSandboxVariants.Kind.EMPTY));
        assertEquals("custom", CoopSandboxVariants.labelFor("wolf", "custom",
                CoopSandboxVariants.Kind.DEFAULT));
    }

    @Test
    void anEmptyIdIsNeverAChoiceAndTheEmptyHullIsOptional() {
        List<CoopSandboxVariants.Choice> choices = CoopSandboxVariants.build("wolf",
                java.util.Arrays.asList("wolf_Standard", null, " "), List.of(), "");
        assertEquals(1, choices.size());
        assertFalse(choices.get(0).rowLabel().contains("(empty)"));
    }

    @Test
    void indexOfFallsBackToTheFirstAndCycleWraps() {
        List<CoopSandboxVariants.Choice> choices = CoopSandboxVariants.build("wolf",
                List.of("wolf_A", "wolf_B"), List.of(), "wolf_empty");
        assertEquals(1, CoopSandboxVariants.indexOf(choices, "wolf_B"));
        assertEquals(0, CoopSandboxVariants.indexOf(choices, "gone"));
        assertEquals(2, CoopSandboxVariants.cycle(choices, 0, -1));
        assertEquals(0, CoopSandboxVariants.cycle(choices, 2, 1));
        assertEquals(0, CoopSandboxVariants.cycle(List.of(), 5, 1));
    }

    @Test
    void idAtIsBoundedAndTheSavedRowSaysSaved() {
        List<CoopSandboxVariants.Choice> choices = CoopSandboxVariants.build("wolf",
                List.of(), List.of("wolf_Mine"), "");
        assertEquals("", CoopSandboxVariants.idAt(choices, -1));
        assertEquals("", CoopSandboxVariants.idAt(choices, 1));
        assertEquals("wolf_Mine", CoopSandboxVariants.idAt(choices, 0));
        assertTrue(choices.get(0).rowLabel().endsWith("(saved)"));
        assertTrue(choices.get(0).isValid());
    }
}
