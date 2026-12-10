package coop.time;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * P4a (experimental): the calendar gap must be closed one day at a time. A single jump of months
 * fires vanilla's monthly tick once per skipped month in the same frame - colony income, market
 * refresh and intel updates all at once - which is why this whole behaviour ships behind
 * {@code coop.experimental}.
 */
class CoopCalendarCatchUpTest {

    private static final long DAY = CoopCalendarCatchUp.DAY_MILLIS;

    @Test
    void aDayBehindAdvancesOneDay() {
        assertEquals(1, CoopCalendarCatchUp.daysToAdvance(100L * DAY, 99L * DAY, 1));
    }

    @Test
    void aYearBehindStillAdvancesOneDayBecauseTheCapIsRespected() {
        assertEquals(1, CoopCalendarCatchUp.daysToAdvance(365L * DAY, 0L + DAY, 1));
    }

    @Test
    void theCapIsTheCeiling() {
        assertEquals(3, CoopCalendarCatchUp.daysToAdvance(10L * DAY, 0L + DAY, 3));
        assertEquals(9, CoopCalendarCatchUp.daysToAdvance(10L * DAY, 0L + DAY, 30));
    }

    @Test
    void neverMovesBackwardsOrOnTheSameDay() {
        assertEquals(0, CoopCalendarCatchUp.daysToAdvance(99L * DAY, 100L * DAY, 1),
                "being ahead is never corrected by moving the clock back");
        assertEquals(0, CoopCalendarCatchUp.daysToAdvance(100L * DAY, 100L * DAY, 1));
    }

    @Test
    void aPartialDayIsLatencyNotDrift() {
        assertEquals(0, CoopCalendarCatchUp.daysToAdvance(100L * DAY + 1_000L, 100L * DAY + 999_000L, 1));
    }

    @Test
    void nonsenseInputsDoNothing() {
        assertEquals(0, CoopCalendarCatchUp.daysToAdvance(0L, DAY, 1));
        assertEquals(0, CoopCalendarCatchUp.daysToAdvance(DAY, 0L, 1));
        assertEquals(0, CoopCalendarCatchUp.daysToAdvance(10L * DAY, DAY, 0));
        assertEquals(0, CoopCalendarCatchUp.daysToAdvance(10L * DAY, DAY, -5));
    }
}
