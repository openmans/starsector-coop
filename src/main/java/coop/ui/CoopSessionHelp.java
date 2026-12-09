package coop.ui;

import java.util.List;

/**
 * R4: the short in-game reference shown by {@code Intel -> Coop Session -> Help}.
 *
 * <p><b>Why a dozen lines and not a manual.</b> Every question this answers is one a player asks in the
 * first ten minutes of a session — which key does what, where the kick control is, which file to
 * attach to a bug report — and every one of them is a dead end in a game with no clipboard: a player
 * cannot copy a paragraph out of the intel screen, so anything longer than a line gets re-typed by
 * hand into a support thread. Ten single-line bullets is what fits on one screen at the default
 * resolution and what a player can read while the game is paused.
 *
 * <p><b>Content is deliberately operational.</b> Each item names the exact key, screen or file, not
 * the mechanism behind it: {@code F11} rather than "the marker service", {@code starsector.log}
 * rather than "the log". The support codes ({@code COOP-*}) are spelled with their literal prefixes
 * because that is what a player searches for in the file.
 *
 * <p><b>Pure text.</b> No engine calls and no rendering: {@link CoopSessionIntel} draws the list, so
 * the wording is unit-testable on both languages without a tooltip. Every string goes through
 * {@link CoopUiLang#tr(String, String)}, so the panel follows the same language toggle as the rest of
 * the mod and switches while the page is open.
 */
public final class CoopSessionHelp {

    /**
     * <p>The roadmap's floor and ceiling for this list. Held here rather than in a test so the page and
     * the test agree on what "short" means; a growing list is a decision, not an accident. Fourteen
     * since R4's help line for the Coop Session page itself joined R8.4's copy-report button — the
     * page a player is told to open before asking for help now explains itself. Fifteen since R13's
     * standing "join the fight in this system" line: a battle that runs without a shared pause is a
     * screen nobody has seen before, and it must be explained where players look for keys.
     */
    public static final int MIN_ITEMS = 8;
    public static final int MAX_ITEMS = 15;

    private CoopSessionHelp() {
    }

    /** Section heading above the list. */
    public static String heading() {
        return CoopUiLang.tr("Help", "Помощь");
    }

    /** One gray line under the heading: what this panel is for. */
    public static String intro() {
        return CoopUiLang.tr(
                "Keys, screens and log codes: the short support checklist.",
                "Клавиши, экраны и коды лога: короткая памятка для поддержки.");
    }

    /**
     * The list, in the order a session goes wrong: the two hotkeys you need while playing, the marker
     * you press when something breaks, then the screens and files a helper asks about, then the log
     * codes.
     *
     * <p>Every item is one line, no embedded newlines: the page adds its own bullet and padding, and
     * a wrapped bullet reads as two items.
     */
    public static List<String> items() {
        return List.of(
                CoopUiLang.tr(
                        "F7 - host / join: the title screen's green CO-OP button or F7 in a campaign opens the host-or-join lobby; F8 - chat: Enter sends, Esc closes.",
                        "F7 - хост / подключение: зелёная кнопка CO-OP на титуле или F7 в кампании открывает лобби \"хост или подключиться\"; F8 - чат: Enter отправляет, Esc закрывает."),
                CoopUiLang.tr(
                        "Coop Session (Intel, Coop tag): this page - role, link, partner, pause release, partner rights, desync repair, Copy Report and Help.",
                        "Coop Session (Intel, вкладка Coop): эта страница - роль, связь, напарник, снятие паузы, права напарника, починка десинка, «Скопировать отчёт» и «Помощь»."),
                CoopUiLang.tr(
                        "F9 - partner's fleet: the game's own ship cards for the other player (hull, weapons, mods, CR); no trade, no battle.",
                        "F9 - флот напарника: родные карточки кораблей второго игрока (корпус, оружие, моды, CR); без торговли и боя."),
                CoopUiLang.tr(
                        "F11 - marker: writes a COOP-MARK line into both players' starsector.log. Press it the moment a bug happens.",
                        "F11 - метка: пишет строку COOP-MARK в starsector.log обоих игроков. Жмите сразу в момент бага."),
                CoopUiLang.tr(
                        "F10 - mark for the partner: the open dialog's target or your course on the map; he gets an arrow and the distance.",
                        "F10 - метка напарнику: цель открытого диалога или ваш курс на карте; у напарника стрелка и дистанция."),
                CoopUiLang.tr(
                        "Row under COOP: where your partner is - Артур · Al Gebbar · 1 240 su, or another system, or no data.",
                        "Строка под COOP: где напарник - Артур · Al Gebbar · 1 240 su, либо «другая система», либо «нет данных»."),
                CoopUiLang.tr(
                        "Battle invite: live piloting, or an AI ally and an observer view of the fight.",
                        "Приглашение в бой: живое пилотирование или ИИ-союзник и просмотр боя наблюдателем."),
                CoopUiLang.tr(
                        "Battle banner: if your partner is already fighting in this system, the line under COOP offers Join - and it stays until the fight ends.",
                        "Баннер боя: если напарник уже воюет в этой системе, строка под COOP предлагает «Вступить» - и остаётся до конца боя."),
                CoopUiLang.tr(
                        "Players / Kick: the host's Players section is on this page. Kick removes one guest after a confirmation.",
                        "Игроки / Kick: раздел \"Игроки\" у хоста на этой странице. \"Выгнать\" убирает гостя после подтверждения."),
                CoopUiLang.tr(
                        "The COOP row on the HUD: ping, jitter, then ok / warn / degraded, plus loss, tcp fallback and drop counts.",
                        "Строка COOP в HUD: ping, джиттер, затем ok / warn / degraded, плюс потери, tcp fallback и drop."),
                CoopUiLang.tr(
                        "Files for a bug: starsector.log in the Starsector folder, plus the launcher's \"Bug report\" zip (log + settings + save).",
                        "Файлы для бага: starsector.log в папке Starsector и zip из \"Bug report\" в лаунчере (лог + настройки + сейв)."),
                CoopUiLang.tr(
                        "Copy report: Intel - Coop Session - \"Copy Report\": build, game, mods, COOP codes and the last log lines in one block.",
                        "Скопировать отчёт: Intel - Coop Session - «Скопировать отчёт»: билд, игра, моды, коды COOP и последние строки лога одним блоком."),
                CoopUiLang.tr(
                        "COOP-CRYPTO - the two installs could not open each other's frames: check that coop.password and coop.encryption match.",
                        "COOP-CRYPTO - установки не смогли расшифровать кадры друг друга: проверьте, что coop.password и coop.encryption совпадают."),
                CoopUiLang.tr(
                        "COOP-MODS - the mod sets differ; the marker line lists each mod's version on the host and on the guest side.",
                        "COOP-MODS - наборы модов различаются; в строке метки версии каждого мода у хоста и у гостя."),
                CoopUiLang.tr(
                        "COOP-SEED / COOP-GAME / COOP-SESSION - different sector, wrong Starsector version, session could not be resumed.",
                        "COOP-SEED / COOP-GAME / COOP-SESSION - другой сектор, неверная версия Starsector, сессия не продолжилась."));
    }

    /**
     * The label on the button that opens and closes this list. One control, two states, because a
     * page with a permanent help panel would push the live sections off the bottom of the screen.
     */
    public static String buttonLabel(boolean open) {
        return open ? CoopUiLang.tr("Hide help", "Скрыть справку")
                : CoopUiLang.tr("Help", "Помощь");
    }
}
