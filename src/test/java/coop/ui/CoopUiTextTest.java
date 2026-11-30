package coop.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Wording of the title card badge and the three status lines that fill the dialog's lower band. */
class CoopUiTextTest {

    @Test
    void statusBadgeWordsAreRussianByDefault() {
        assertEquals("ОНЛАЙН", CoopUiText.dockStatus("ONLINE", true));
        assertEquals("ВЫКЛЮЧЕН", CoopUiText.dockStatus("OFFLINE", true));
        assertEquals("ПОДКЛЮЧЕНИЕ", CoopUiText.dockStatus("CONNECTING", true));
        assertEquals("ОШИБКА", CoopUiText.dockStatus("ERROR", true));
        assertEquals("ONLINE", CoopUiText.dockStatus("ONLINE", false));
        assertEquals("OFFLINE", CoopUiText.dockStatus(null, false));
    }

    @Test
    void informationLinesReadAsHostOrGuestWithThePort() {
        assertEquals("Режим: хост · порт 7777", CoopUiText.dockModeHost(7777, true));
        assertEquals("Mode: host · port 7777", CoopUiText.dockModeHost(7777, false));
        assertEquals("Режим: гость · 10.2.3.12:7777", CoopUiText.dockModeGuest("10.2.3.12:7777", true));
        assertEquals("Режим: не настроен", CoopUiText.dockModeNone(true));
    }

    @Test
    void hostStatusLinesCarryInviteUpnpAndAHintAndNeverAnEmptyRow() {
        String longInvite = "coop://203.0.113.9:7777/MN-5618709733648508859?pw=&size=normal&age=mixed&id=save_alpha";
        String[] lines = CoopUiText.hostStatusLines(longInvite, 7777, true, "", true);
        assertEquals(3, lines.length);
        assertTrue(lines[0].startsWith("Приглашение: "));
        assertTrue(lines[0].contains("…"), "a long invite is elided in the middle");
        assertTrue(lines[0].length() <= "Приглашение: ".length() + CoopUiText.INVITE_MAX_CHARS);
        assertEquals("UPnP: авто  ·  порт 7777", lines[1]);
        assertFalse(lines[2].isBlank());

        String[] noInvite = CoopUiText.hostStatusLines("", 7777, false, "", true);
        assertEquals("Приглашение: ещё не создано", noInvite[0]);
        assertEquals("UPnP: выкл  ·  порт 7777", noInvite[1]);

        String[] withStatus = CoopUiText.hostStatusLines(null, 7777, true, "Инвайт скопирован!", true);
        assertEquals("Инвайт скопирован!", withStatus[2]);
        for (String line : withStatus) {
            assertNotNull(line);
            assertFalse(line.isBlank());
        }
    }

    @Test
    void joinStatusLinesNameTheHostAndTheInviteSeed() {
        String[] lines = CoopUiText.joinStatusLines("10.2.3.12:7777", "MN-1234567890", "", true);
        assertEquals("Хост: 10.2.3.12:7777", lines[0]);
        assertEquals("Сид: MN-1234567890", lines[1]);
        assertFalse(lines[2].isBlank());

        String[] empty = CoopUiText.joinStatusLines("", "", "", false);
        assertEquals("Host: not set yet", empty[0]);
        assertEquals("The seed arrives with the invite", empty[1]);
    }

    @Test
    void truncateMiddleKeepsBothEndsAndTheBudget() {
        String longText = "coop://203.0.113.9:7777/MN-5618709733648508859?pw=x";
        String cut = CoopUiText.truncateMiddle(longText, 24);
        assertEquals(24, cut.length());
        assertTrue(cut.contains("…"));
        assertTrue(cut.startsWith("coop://"));
        assertTrue(cut.endsWith(longText.substring(longText.length() - 10)));

        assertEquals("short", CoopUiText.truncateMiddle("short", 24));
        assertEquals("", CoopUiText.truncateMiddle(null, 24));
    }
}
