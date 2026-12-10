package coop.launcher;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The pure half of auto-update: which paths a swap uses and which releases are allowed to replace
 * what is installed. No disk, no network, no launcher window.
 */
class CoopUpdatePlanTest {

    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private static Path modDir(Path temp) {
        return temp.resolve("Starsector").resolve("mods").resolve("coop");
    }

    @Test
    void digestAcceptsGitHubAndBareSha256InAnyCase(@TempDir Path temp) {
        assertEquals(SHA, CoopUpdatePlan.parseSha256("sha256:" + SHA));
        assertEquals(SHA, CoopUpdatePlan.parseSha256("SHA256:" + SHA.toUpperCase()));
        assertEquals(SHA, CoopUpdatePlan.parseSha256("  " + SHA + "  "));
        assertEquals(SHA, CoopUpdatePlan.parseSha256(SHA.toUpperCase()));
    }

    @Test
    void digestRejectsAnythingThatIsNotSha256() {
        assertEquals("", CoopUpdatePlan.parseSha256(null));
        assertEquals("", CoopUpdatePlan.parseSha256(""));
        assertEquals("", CoopUpdatePlan.parseSha256("sha256:"));
        assertEquals("", CoopUpdatePlan.parseSha256("md5:" + SHA));
        assertEquals("", CoopUpdatePlan.parseSha256("sha1:" + SHA));
        assertEquals("", CoopUpdatePlan.parseSha256(SHA.substring(1)), "63 hex chars is not a hash");
        assertEquals("", CoopUpdatePlan.parseSha256(SHA + "0"), "65 hex chars is not a hash");
        assertEquals("", CoopUpdatePlan.parseSha256(SHA.substring(0, 63) + "g"),
                "a non-hex character is not a hash");
    }

    @Test
    void planNamesTheStagingAndBackupFoldersNextToTheMod(@TempDir Path temp) {
        CoopUpdatePlan.Result result = CoopUpdatePlan.forInstall(modDir(temp), "0.4.6", "v0.5.0",
                "sha256:" + SHA);

        assertTrue(result.ok(), result.message());
        CoopUpdatePlan.Plan plan = result.plan();
        assertNotNull(plan);
        assertEquals(modDir(temp), plan.modDir());
        assertEquals(temp.resolve("Starsector/mods/coop.new"), plan.stagingDir());
        assertEquals(temp.resolve("Starsector/mods/coop.bak-0.4.6"), plan.backupDir());
        assertEquals(temp.resolve("Starsector/mods/.coop-update"), plan.tempDir());
        assertEquals(temp.resolve("Starsector/mods/.coop-update/coop-0.5.0.zip"), plan.downloadFile());
        assertEquals("0.4.6", plan.fromVersion());
        assertEquals("0.5.0", plan.toVersion());
        assertEquals(SHA, plan.sha256());
    }

    @Test
    void aDifferentModFolderNameKeepsItsOwnPrefix(@TempDir Path temp) {
        Path dir = temp.resolve("mods").resolve("coop-dev");

        CoopUpdatePlan.Result result = CoopUpdatePlan.forInstall(dir, "1.0", "1.1", SHA);

        assertTrue(result.ok(), result.message());
        assertEquals(temp.resolve("mods/coop-dev.new"), result.plan().stagingDir());
        assertEquals(temp.resolve("mods/coop-dev.bak-1.0"), result.plan().backupDir());
    }

    @Test
    void anOlderReleaseIsRefused(@TempDir Path temp) {
        CoopUpdatePlan.Result result = CoopUpdatePlan.forInstall(modDir(temp), "0.4.6", "0.4.5", SHA);

        assertFalse(result.ok());
        assertEquals(CoopUpdatePlan.Problem.OLDER_VERSION, result.problem());
        assertNull(result.plan());
        assertTrue(result.message().contains("newer installed"), result.message());
    }

    @Test
    void theSameReleaseIsRefused(@TempDir Path temp) {
        CoopUpdatePlan.Result result = CoopUpdatePlan.forInstall(modDir(temp), "0.4.6", "v0.4.6", SHA);

        assertFalse(result.ok());
        assertEquals(CoopUpdatePlan.Problem.NOT_NEWER, result.problem());
    }

    @Test
    void aNewerReleaseIsAllowed(@TempDir Path temp) {
        assertTrue(CoopUpdatePlan.forInstall(modDir(temp), "0.4.6", "0.4.10", SHA).ok(),
                "0.4.10 is above 0.4.6 numerically");
        assertTrue(CoopUpdatePlan.forInstall(modDir(temp), "0.4.6", "1.0.0", SHA).ok());
    }

    @Test
    void anExperimentalBuildUpgradesItsPredecessorOnTheExperimentalChannel(@TempDir Path temp) {
        assertTrue(CoopUpdatePlan.forInstall(modDir(temp), "0.7.0-exp.4", "0.7.0-exp.5", SHA,
                        CoopUpdateCheck.Channel.EXPERIMENTAL).ok(),
                "same number, higher exp serial is a real update");
        assertFalse(CoopUpdatePlan.forInstall(modDir(temp), "0.7.0-exp.4", "0.7.0-exp.4", SHA,
                        CoopUpdateCheck.Channel.EXPERIMENTAL).ok(),
                "the same exp build is still not newer");
    }

    @Test
    void theExperimentalChannelAllowsAFinalReleaseToReplaceItsPreRelease(@TempDir Path temp) {
        assertTrue(CoopUpdatePlan.forInstall(modDir(temp), "0.7.0-exp.4", "0.7.0", SHA,
                CoopUpdateCheck.Channel.EXPERIMENTAL).ok());
    }

    @Test
    void anUnknownInstalledVersionIsRefused(@TempDir Path temp) {
        CoopUpdatePlan.Result result = CoopUpdatePlan.forInstall(modDir(temp), "", "0.5.0", SHA);

        assertFalse(result.ok());
        assertEquals(CoopUpdatePlan.Problem.INSTALLED_VERSION_UNKNOWN, result.problem());
    }

    @Test
    void aMissingTargetVersionIsRefused(@TempDir Path temp) {
        CoopUpdatePlan.Result result = CoopUpdatePlan.forInstall(modDir(temp), "0.4.6", " ", SHA);

        assertFalse(result.ok());
        assertEquals(CoopUpdatePlan.Problem.TARGET_VERSION_MISSING, result.problem());
    }

    @Test
    void aMissingDigestIsRefused(@TempDir Path temp) {
        CoopUpdatePlan.Result result = CoopUpdatePlan.forInstall(modDir(temp), "0.4.6", "0.5.0", "");

        assertFalse(result.ok());
        assertEquals(CoopUpdatePlan.Problem.DIGEST_MISSING, result.problem());
        assertTrue(result.message().contains("unverified"), result.message());
    }

    @Test
    void aMalformedDigestIsRefused(@TempDir Path temp) {
        CoopUpdatePlan.Result result = CoopUpdatePlan.forInstall(modDir(temp), "0.4.6", "0.5.0",
                "md5:" + SHA);

        assertFalse(result.ok());
        assertEquals(CoopUpdatePlan.Problem.DIGEST_MALFORMED, result.problem());
    }

    @Test
    void aModFolderWithoutAParentCannotBePlanned(@TempDir Path temp) {
        assertEquals(CoopUpdatePlan.Problem.NO_MOD_FOLDER,
                CoopUpdatePlan.forInstall(temp.resolve("coop").getRoot(), "0.4.6", "0.5.0", SHA).problem());
        assertFalse(CoopUpdatePlan.forInstall(null, "0.4.6", "0.5.0", SHA).ok());
    }

    @Test
    void unsafeVersionCharactersBecomeDashes() {
        assertEquals("0.4.6", CoopUpdatePlan.safeVersion("0.4.6"));
        assertEquals("0.4.6-rc1", CoopUpdatePlan.safeVersion("0.4.6-rc1"));
        assertEquals("0-4-6", CoopUpdatePlan.safeVersion("0/4:6"));
        assertEquals("unknown", CoopUpdatePlan.safeVersion("   "));
        assertEquals("0.4.6", CoopUpdatePlan.safeVersion("..0.4.6.."),
                "a folder name must not end in a dot on Windows");
    }
}
