package coop.ui;

import coop.config.CoopOptionsRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8.7's read-only rights list: every line says the truth the policy and the mechanism behind it can
 * support, in both languages. Pure: a map stands in for the live policy.
 */
class CoopPartnerRightsTest {

    @BeforeEach
    void englishByDefault() {
        CoopUiLang.setRussian(false);
    }

    @AfterEach
    void restoreRussian() {
        CoopUiLang.setRussian(true);
    }

    private static Map<String, String> defaults() {
        return Map.of(
                CoopOptionsRegistry.INCOME_SPLIT, "equal",
                CoopOptionsRegistry.LOOT_SPLIT, "equal",
                CoopOptionsRegistry.ALLY_JOIN_RANGE, "3000",
                CoopOptionsRegistry.ALLOW_GUEST_PAUSE, "true");
    }

    @Test
    void theSectionHasOneLinePerRightAndNoEmptyLine() {
        List<CoopPartnerRights.Right> rights = CoopPartnerRights.rights(defaults()::get);

        assertEquals(CoopPartnerRights.ROWS, rights.size());
        for (CoopPartnerRights.Right right : rights) {
            assertFalse(right.title().isBlank(), "a right without a title is a bullet to nowhere");
            assertFalse(right.state().isBlank(), "a right without an answer is worse than none: " + right);
        }
    }

    @Test
    void theDefaultAnswersMatchWhatThisBuildActuallyDoes() {
        String all = String.join("\n", CoopPartnerRights.rights(defaults()::get)
                .stream().map(r -> r.title() + ": " + r.state()).toList());

        assertTrue(all.contains("Shared storage"), all);
        assertTrue(all.contains("unlocked"), "storage is shared where the locker is unlocked: " + all);
        assertTrue(all.contains("Credits") && all.contains("equal"),
                "credits are per player and colony income splits equally: " + all);
        assertTrue(all.contains("Join your battles") && all.contains("3000 su"), all);
        assertTrue(all.contains("Found colonies") && all.contains("both players"), all);
        assertTrue(all.contains("Remove or change industries") && all.contains("one editor"), all);
        assertTrue(all.contains("Pause the world") && all.contains("guest may"), all);
    }

    @Test
    void aChangedPolicyChangesTheAnswerWithoutMovingTheLine() {
        Map<String, String> changed = Map.of(
                CoopOptionsRegistry.INCOME_SPLIT, "host-banks",
                CoopOptionsRegistry.LOOT_SPLIT, "pilot-keeps",
                CoopOptionsRegistry.ALLY_JOIN_RANGE, "900",
                CoopOptionsRegistry.ALLOW_GUEST_PAUSE, "false");

        String all = String.join("\n", CoopPartnerRights.rights(changed::get)
                .stream().map(r -> r.title() + ": " + r.state()).toList());

        assertTrue(all.contains("host-banks"), all);
        assertTrue(all.contains("pilot-keeps"), all);
        assertTrue(all.contains("900 su"), all);
        assertTrue(all.contains("only the host may pause"), all);
        assertFalse(all.contains("guest may use the pause key"), all);
    }

    @Test
    void theRowsThatHaveAnEditorNameTheirOption() {
        Map<String, CoopPartnerRights.Right> byTitle = new java.util.LinkedHashMap<>();
        for (CoopPartnerRights.Right right : CoopPartnerRights.rights(defaults()::get)) {
            byTitle.put(right.title(), right);
        }

        assertEquals(CoopOptionsRegistry.INCOME_SPLIT, byTitle.get("Credits").optionKey());
        assertEquals(CoopOptionsRegistry.ALLY_JOIN_RANGE,
                byTitle.get("Join your battles").optionKey());
        assertEquals(CoopOptionsRegistry.ALLOW_GUEST_PAUSE,
                byTitle.get("Pause the world").optionKey());
        assertFalse(byTitle.get("Shared storage").configurable(),
                "storage is a mechanism, not a toggle - there is no row to jump to");
        assertFalse(byTitle.get("Remove or change industries").configurable());
    }

    @Test
    void theRussianListSaysTheSameThings() {
        CoopUiLang.setRussian(true);
        String all = String.join("\n", CoopPartnerRights.rights(defaults()::get)
                .stream().map(r -> r.title() + ": " + r.state()).toList());

        assertTrue(all.contains("Общий склад"), all);
        assertTrue(all.contains("Кредиты") && all.contains("У каждого свои"), all);
        assertTrue(all.contains("Начинать бой за двоих") && all.contains("3000 su"), all);
        assertTrue(all.contains("Основывать колонии") && all.contains("обоим"), all);
        assertTrue(all.contains("Снимать и менять индустрии"), all);
        assertTrue(all.contains("Ставить мир на паузу") && all.contains("гость тоже"), all);
        assertEquals("Что можно напарнику", CoopPartnerRights.heading());
    }

    @Test
    void aMissingOrBrokenPolicyFallsBackToTheRegistryDefaults() {
        // null function and a function that throws on every key both degrade to the shipped defaults;
        // the page must never draw a half-empty rights list because a policy read failed.
        String fromNull = String.join("\n", CoopPartnerRights.rights(null)
                .stream().map(CoopPartnerRights.Right::state).toList());
        String fromThrower = String.join("\n", CoopPartnerRights.rights(key -> {
            throw new IllegalStateException("no policy");
        }).stream().map(CoopPartnerRights.Right::state).toList());

        assertEquals(fromNull, fromThrower);
        assertTrue(fromNull.contains("3000 su"), fromNull);
    }
}
