package coop.ui;

/**
 * Player-facing wording and the two formatting rules of the in-game co-op surfaces: the status
 * badge words and the three status lines that fill the dialog's lower band.
 *
 * <p>Pure string work, no engine objects, so the Russian-by-default wording and the "never an empty
 * line" rule are assertable headlessly.
 */
public final class CoopUiText {

    /** Longest an invitation URI is allowed to grow before the middle is elided. */
    static final int INVITE_MAX_CHARS = 64;

    private CoopUiText() {
    }

    /** Status badge of the title card: ONLINE / CONNECTING / TRANSFER / LAUNCHING / ERROR / OFFLINE. */
    static String dockStatus(String state, boolean russian) {
        return switch (state == null ? "OFFLINE" : state) {
            case "ONLINE" -> russian ? "ОНЛАЙН" : "ONLINE";
            case "CONNECTING" -> russian ? "ПОДКЛЮЧЕНИЕ" : "CONNECTING";
            case "TRANSFER" -> russian ? "ПЕРЕДАЧА" : "TRANSFER";
            case "LAUNCHING" -> russian ? "ЗАПУСК" : "LAUNCHING";
            case "ERROR" -> russian ? "ОШИБКА" : "ERROR";
            default -> russian ? "ВЫКЛЮЧЕН" : "OFFLINE";
        };
    }

    /** Second information line while hosting: {@code Режим: хост · порт 7777}. */
    static String dockModeHost(int port, boolean russian) {
        return russian ? "Режим: хост · порт " + port : "Mode: host · port " + port;
    }

    /** Second information line with a remembered partner address. */
    static String dockModeGuest(String target, boolean russian) {
        String label = target == null ? "" : target.trim();
        return russian ? "Режим: гость · " + label : "Mode: guest · " + label;
    }

    /** Second information line when nothing is configured yet. */
    static String dockModeNone(boolean russian) {
        return russian ? "Режим: не настроен" : "Mode: not configured";
    }

    /**
     * The three lines of the dialog's status band while hosting: the invitation the partner will
     * receive, the UPnP state with the port, and the hint (or the session's own status message).
     * Every entry is non-empty, so the band never shows a blank row.
     */
    static String[] hostStatusLines(String inviteUri, int port, boolean upnpAuto,
                                    String statusText, boolean russian) {
        String invite = inviteUri == null ? "" : inviteUri.trim();
        String line1 = invite.isEmpty()
                ? (russian ? "Приглашение: ещё не создано" : "Invite: not created yet")
                : (russian ? "Приглашение: " : "Invite: ") + truncateMiddle(invite, INVITE_MAX_CHARS);
        String line2 = russian
                ? "UPnP: " + (upnpAuto ? "авто" : "выкл") + "  ·  порт " + port
                : "UPnP: " + (upnpAuto ? "auto" : "off") + "  ·  port " + port;
        String line3 = statusText == null || statusText.trim().isEmpty()
                ? (russian
                        ? "«Открыть лобби», затем «Новая игра» или «Загрузить»."
                        : "Open the lobby, then New Game or Load Game.")
                : statusText.trim();
        return new String[] { line1, line2, line3 };
    }

    /** The three status-band lines on the Join tab. */
    static String[] joinStatusLines(String target, String seed, String statusText, boolean russian) {
        String host = target == null ? "" : target.trim();
        String line1 = host.isEmpty()
                ? (russian ? "Хост: ещё не задан" : "Host: not set yet")
                : (russian ? "Хост: " : "Host: ") + host;
        String inviteSeed = seed == null ? "" : seed.trim();
        String line2 = inviteSeed.isEmpty()
                ? (russian ? "Сид придёт вместе с приглашением" : "The seed arrives with the invite")
                : (russian ? "Сид: " : "Seed: ") + inviteSeed;
        String line3 = statusText == null || statusText.trim().isEmpty()
                ? (russian
                        ? "После подключения выберите «Новая игра» или «Загрузить»."
                        : "After connecting, pick New Game or Load Game.")
                : statusText.trim();
        return new String[] { line1, line2, line3 };
    }

    /** Keeps both ends of a long string, eliding the middle with a single ellipsis. */
    static String truncateMiddle(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        if (maxChars <= 3 || text.length() <= maxChars) {
            return text;
        }
        int head = (maxChars - 1) / 2;
        int tail = maxChars - 1 - head;
        return text.substring(0, head) + "…" + text.substring(text.length() - tail);
    }
}
