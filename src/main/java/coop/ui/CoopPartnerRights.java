package coop.ui;

import coop.config.CoopOptionsPolicy;
import coop.config.CoopOptionsRegistry;

import java.util.List;
import java.util.function.Function;

/**
 * R8.7 "one screen of rights": what the other player is allowed to do in this campaign, in one
 * read-only list on the Coop Session page.
 *
 * <p><b>Why this is not a second options page.</b> The rules already live in
 * {@code coop.*} and are edited in Coop Options. What was missing was the answer to a simpler
 * question - "can my partner take from the shared locker, spend our money, start a fight, found a
 * colony, pull an industry?" - which no single row answered, because the truthful answer is
 * sometimes "both of you, always" and sometimes a value buried in another option. This class says
 * that answer once per line and links to the editor for everything that is actually set there.
 *
 * <p><b>Only facts the code can back.</b> Each line is derived from a live policy value or from a
 * mechanism that exists in this build:
 * <ul>
 *   <li>shared storage is unlocked per market by {@code CoopStorageUnlock}, not by a toggle;</li>
 *   <li>credits are per player; colony income is split by {@code coop.incomeSplit};</li>
 *   <li>battle joining is allowed inside {@code coop.allyJoinRange}, and loot is split by
 *       {@code coop.lootSplit};</li>
 *   <li>every colony is formally owned by both players, and colony edits are serialized by
 *       {@code CoopColonyManagement} - so founding and removing industries are both "yes, shared",
 *       not a permission either side can revoke.</li>
 * </ul>
 *
 * <p>Pure: the policy is read through a function, so the wording and every derived state are
 * unit-tested without a running campaign.
 */
public final class CoopPartnerRights {

    /** One read-only line: what the right is, its current answer, and the option behind it (or ""). */
    public record Right(String title, String state, String optionKey) {
        public Right {
            title = title == null ? "" : title;
            state = state == null ? "" : state;
            optionKey = optionKey == null ? "" : optionKey;
        }

        /** True when Coop Options has a row that changes this answer. */
        public boolean configurable() {
            return !optionKey.isEmpty();
        }
    }

    /**
     * How many lines the section holds. The roadmap named five topics; the pause key is the sixth
     * and is the one players ask about first when the world stops. Held here so a growing list is a
     * decision the test can see.
     */
    public static final int ROWS = 6;

    private CoopPartnerRights() {
    }

    /** Section heading, matching the page's other RU/EN headings. */
    public static String heading() {
        return CoopUiLang.tr("What your partner may do", "Что можно напарнику");
    }

    /** One gray line under the heading: this is a reading, not another editor. */
    public static String intro() {
        return CoopUiLang.tr(
                "The live rules of this campaign. Read-only here; every editable row is in Coop Options.",
                "Действующие правила этой кампании. Здесь только чтение; редактируются они в Coop Options.");
    }

    /** Label on the button that jumps to the editor. */
    public static String openOptionsLabel() {
        return CoopUiLang.tr("Open Coop Options", "Открыть Coop Options");
    }

    /**
     * The list, in the order a player asks about it: storage, money, battle, colonies, industries,
     * pause.
     *
     * @param policyValue the current value of a {@code coop.*} key; null is tolerated and falls back
     *                    to the registry default
     */
    public static List<Right> rights(Function<String, String> policyValue) {
        Function<String, String> value = policyValue == null ? key -> null : policyValue;
        String income = valueOf(value, CoopOptionsRegistry.INCOME_SPLIT);
        String loot = valueOf(value, CoopOptionsRegistry.LOOT_SPLIT);
        String joinRange = valueOf(value, CoopOptionsRegistry.ALLY_JOIN_RANGE);
        String guestPause = valueOf(value, CoopOptionsRegistry.ALLOW_GUEST_PAUSE);

        return List.of(
                new Right(
                        CoopUiLang.tr("Shared storage", "Общий склад"),
                        CoopUiLang.tr(
                                "Shared at any market one of you has unlocked; there is no separate permission.",
                                "Общий на любой станции, где склад разблокировал кто-то из вас; отдельного разрешения нет."),
                        ""),
                new Right(
                        CoopUiLang.tr("Credits", "Кредиты"),
                        CoopUiLang.tr(
                                "Each player keeps their own. Colony income is split \"" + income
                                        + "\"; transfers go through Coop Options.",
                                "У каждого свои. Доход колоний делится как \"" + income
                                        + "\"; переводы - через Coop Options."),
                        CoopOptionsRegistry.INCOME_SPLIT),
                new Right(
                        CoopUiLang.tr("Join your battles", "Начинать бой за двоих"),
                        CoopUiLang.tr(
                                "Yes, inside " + joinRange + " su; after the fight loot is split \""
                                        + loot + "\".",
                                "Да, в радиусе " + joinRange + " su; после боя добыча делится как \""
                                        + loot + "\"."),
                        CoopOptionsRegistry.ALLY_JOIN_RANGE),
                new Right(
                        CoopUiLang.tr("Found colonies", "Основывать колонии"),
                        CoopUiLang.tr(
                                "Yes - every colony formally belongs to both players.",
                                "Да - каждая колония формально принадлежит обоим игрокам."),
                        ""),
                new Right(
                        CoopUiLang.tr("Remove or change industries", "Снимать и менять индустрии"),
                        CoopUiLang.tr(
                                "Yes - colony edits are replicated, one editor at a time.",
                                "Да - правки колоний реплицируются, редактор один за раз."),
                        ""),
                new Right(
                        CoopUiLang.tr("Pause the world", "Ставить мир на паузу"),
                        CoopUiLang.tr(
                                guestPause.equalsIgnoreCase("true")
                                        ? "Yes - the guest may use the pause key too."
                                        : "No - only the host may pause by key; screens still pause normally.",
                                guestPause.equalsIgnoreCase("true")
                                        ? "Да - гость тоже может ставить паузу клавишей."
                                        : "Нет - паузу клавишей ставит только хост; экраны по-прежнему паузят."),
                        CoopOptionsRegistry.ALLOW_GUEST_PAUSE));
    }

    /** The live policy's applied values, or registry defaults when no pump has installed one. */
    public static List<Right> liveRights() {
        return rights(CoopOptionsPolicy::appliedOrDefault);
    }

    private static String valueOf(Function<String, String> policyValue, String key) {
        try {
            String value = policyValue.apply(key);
            return value == null || value.isBlank()
                    ? CoopOptionsRegistry.require(key).defaultValue()
                    : value.trim();
        } catch (RuntimeException | LinkageError ex) {
            return CoopOptionsRegistry.require(key).defaultValue();
        }
    }
}
