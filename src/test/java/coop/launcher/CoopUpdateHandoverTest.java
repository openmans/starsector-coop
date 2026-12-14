package coop.launcher;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live failure on a friend's machine (0.6.9, launcher "Update now"): the launcher runs with
 * {@code -cp mods\coop\jars\*}, so its own JVM holds every jar the swap has to rename. Windows
 * refuses, and the user sees "Could not move the current mod folder aside ... Процесс не может
 * получить доступ к файлу". Elevation does not help. The handover script is the way out, and these
 * are the rules it must obey.
 */
class CoopUpdateHandoverTest {

    private static final Path MOD = Path.of("G:/Starsector/mods/coop");
    private static final Path STAGING = Path.of("G:/Starsector/mods/coop.new");
    private static final Path BACKUP = Path.of("G:/Starsector/mods/coop.bak-0.6.9");

    @Test
    void theScriptWaitsForTheLauncherBeforeTouchingAnything() {
        String script = CoopUpdateHandover.script(MOD, STAGING, BACKUP);
        int wait = script.indexOf(":wait");
        int move = script.indexOf("move ");
        assertTrue(wait >= 0, "there must be a wait loop");
        assertTrue(move > wait, "the swap may only start after the launcher is gone");
        assertTrue(script.contains("tasklist /FI \"PID eq %PID%\""), script);
    }

    @Test
    void theSwapParksTheOldFolderThenMovesTheNewOneIn() {
        String script = CoopUpdateHandover.script(MOD, STAGING, BACKUP);
        int backupMove = script.indexOf("move \"G:\\Starsector\\mods\\coop\" \"G:\\Starsector\\mods\\coop.bak-0.6.9\"");
        int promote = script.indexOf("move \"G:\\Starsector\\mods\\coop.new\" \"G:\\Starsector\\mods\\coop\"");
        assertTrue(backupMove > 0, "the old folder must be parked first:\n" + script);
        assertTrue(promote > backupMove, "then the staged build takes its place");
    }

    @Test
    void aFailedSwapPutsTheOldFolderBack() {
        String script = CoopUpdateHandover.script(MOD, STAGING, BACKUP);
        assertTrue(script.contains("if not exist \"G:\\Starsector\\mods\\coop\\mod_info.json\" ("),
                "the script checks that the new folder really is a mod");
        assertTrue(script.contains("move \"G:\\Starsector\\mods\\coop.bak-0.6.9\" \"G:\\Starsector\\mods\\coop\""),
                "and restores the old one when it is not");
        assertTrue(script.contains("rmdir /S /Q \"G:\\Starsector\\mods\\coop\""),
                "after parking the old folder the broken new one must be removed before restore");
    }

    @Test
    void theLauncherIsStartedAgainOnlyAfterASuccessfulSwap() {
        String script = CoopUpdateHandover.script(MOD, STAGING, BACKUP);
        int check = script.indexOf("mod_info.json");
        int start = script.indexOf("start \"\" \"G:\\Starsector\\mods\\coop\\Starsector Coop Launcher.exe\"");
        assertTrue(start > check, "restart only after the folder is verified");
    }

    @Test
    void pathsWithSpacesAndCyrillicAreQuoted() {
        Path mod = Path.of("D:/Игры/Starsector Coop/mods/coop");
        String script = CoopUpdateHandover.script(mod, mod.resolveSibling("coop.new"),
                mod.resolveSibling("coop.bak-0.6.9"));
        assertTrue(script.contains("\"D:\\Игры\\Starsector Coop\\mods\\coop\""), script);
        assertFalse(script.contains("move D:"), "an unquoted path with a space would break the script");
    }

    @Test
    void theScriptNameLivesInTheScratchFolderTheUpdateCodeOwns() {
        assertEquals(".coop-update", CoopUpdateHandover.SCRATCH_DIR);
        assertEquals("finish-update.cmd", CoopUpdateHandover.SCRIPT_NAME);
        assertTrue(CoopUpdateHandover.script(Path.of("C:/a/coop"), Path.of("C:/a/coop.new"),
                Path.of("C:/a/coop.bak-1")).startsWith("@echo off\r\nchcp 65001"),
                "Cyrillic install paths need the UTF-8 code page in cmd");
    }

    @Test
    void aHeldFolderIsRecognisedInBothLanguagesAndByIdTheType() {
        assertTrue(CoopUpdateInstaller.looksLikeInUse("Access is denied"));
        assertTrue(CoopUpdateInstaller.looksLikeInUse(
                "Процесс не может получить доступ к файлу, так как это файл используется другим процессом"));
        assertTrue(CoopUpdateInstaller.looksLikeInUse(
                "The process cannot access the file because it is being used by another process"));
        assertFalse(CoopUpdateInstaller.looksLikeInUse("No space left on device"));
        assertFalse(CoopUpdateInstaller.looksLikeInUse(null));
    }
}
