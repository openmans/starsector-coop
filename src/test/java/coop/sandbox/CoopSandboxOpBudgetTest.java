package coop.sandbox;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11.2: the ordnance-point total a fit spends against what its hull has. */
class CoopSandboxOpBudgetTest {

    @Test
    void aFitWithinBudgetIsNotOverAndShowsBothTotals() {
        CoopSandboxOpBudget budget = CoopSandboxOpBudget.of(42, 60);
        assertTrue(budget.known());
        assertFalse(budget.over());
        assertEquals(18, budget.free());
        assertEquals(0, budget.overBy());
        assertEquals("OP 42/60", budget.label());
    }

    @Test
    void spendingExactlyTheBudgetIsAllowed() {
        CoopSandboxOpBudget budget = CoopSandboxOpBudget.of(60, 60);
        assertFalse(budget.over());
        assertEquals(0, budget.free());
    }

    @Test
    void aFitOverBudgetSaysByHowMuch() {
        CoopSandboxOpBudget budget = CoopSandboxOpBudget.of(72, 60);
        assertTrue(budget.over());
        assertEquals(-12, budget.free());
        assertEquals(12, budget.overBy());
        assertEquals("OP 72/60 (over by 12)", budget.label());
    }

    @Test
    void anUnknownBudgetNeverBlocks() {
        CoopSandboxOpBudget budget = CoopSandboxOpBudget.unknown();
        assertFalse(budget.known());
        assertFalse(budget.over());
        assertEquals("OP -/-", budget.label());
    }

    @Test
    void negativeTotalsAreClampedAndNullProof() {
        CoopSandboxOpBudget budget = CoopSandboxOpBudget.of(-5, -9);
        assertEquals(0, budget.used());
        assertEquals(0, budget.available());
        assertFalse(budget.over());
    }
}
