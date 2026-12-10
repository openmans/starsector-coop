package coop.launcher;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The disk half of auto-update, against temp installs: the live folder must never be half-written,
 * a bad hash or a bad archive must leave it untouched, and the swap must restore it when the second
 * rename fails.
 */
class CoopUpdateInstallerTest {

    private static final String STOCK_VMPARAMS =
            "-Xms1536m -Xmx1536m -classpath janino.jar;commons-compiler.jar;commons-compiler-jdk.jar;"
                    + "starfarer.api.jar;starfarer_obf.jar;jogg-0.0.7.jar;jorbis-0.0.15.jar;json.jar;"
                    + "jinput.jar;log4j-1.2.9.jar;lwjgl.jar;lwjgl_util.jar;fs.sound_obf.jar;"
                    + "fs.common_obf.jar;xstream-1.4.10.jar com.fs.starfarer.StarfarerLauncher";

    private static final String OLD_VERSION = "0.4.5";
    private static final String NEW_VERSION = "0.4.6";

    @Test
    void stagingUnpacksNextToTheLiveModAndLeavesItUntouched(@TempDir Path temp) throws Exception {
        Path root = createInstall(temp, OLD_VERSION);
        CoopInstallLayout layout = CoopInstallLayout.ofInstallRoot(root.toFile());
        Path zip = writeReleaseZip(temp, NEW_VERSION);

        CoopUpdateInstaller.UpdateResult result = stage(layout, zip, NEW_VERSION);

        assertTrue(result.ok(), result.summary());
        assertTrue(result.staged());
        assertEquals(OLD_VERSION, liveVersion(root), "the live mod must not change during a stage");
        assertEquals("old-coop", Files.readString(root.resolve("mods/coop/jars/coop.jar")));

        Path staging = root.resolve("mods/coop.new");
        assertTrue(Files.isRegularFile(staging.resolve(CoopUpdateInstaller.STAGED_MOD_INFO)));
        assertFalse(Files.exists(staging.resolve("mod_info.json")),
                "a staged tree must not look like a second installed mod to the game");
        assertTrue(Files.isRegularFile(staging.resolve(CoopUpdatePlan.MARKER_FILE)));
        assertEquals(NEW_VERSION, CoopUpdateInstaller.stagedVersion(layout));
        assertFalse(Files.exists(root.resolve("mods/.coop-update/coop-" + NEW_VERSION + ".zip")),
                "the downloaded zip is removed after a successful unpack");
    }

    @Test
    void aWrongSha256LeavesTheLiveModUntouched(@TempDir Path temp) throws Exception {
        Path root = createInstall(temp, OLD_VERSION);
        CoopInstallLayout layout = CoopInstallLayout.ofInstallRoot(root.toFile());
        Path zip = writeReleaseZip(temp, NEW_VERSION);
        CoopUpdateCheck.ReleaseAsset asset = new CoopUpdateCheck.ReleaseAsset(
                NEW_VERSION, "https://example.invalid/tag/v" + NEW_VERSION,
                "https://example.invalid/coop.zip", "coop.zip",
                "sha256:" + "0".repeat(64));

        CoopUpdateInstaller.UpdateResult result = CoopUpdateInstaller.stage(
                layout, OLD_VERSION, asset, copyOf(zip), null);

        assertFalse(result.ok());
        assertFalse(result.staged());
        assertTrue(result.summary().contains("SHA-256"), result.summary());
        assertEquals(OLD_VERSION, liveVersion(root));
        assertFalse(Files.exists(root.resolve("mods/coop.new")),
                "a rejected download must not leave a staging folder behind");
        assertFalse(Files.exists(root.resolve("mods/.coop-update/coop.zip")),
                "the bad zip is deleted");
    }

    @Test
    void aCorruptArchiveIsRejectedAndTheStagingFolderIsRemoved(@TempDir Path temp) throws Exception {
        Path root = createInstall(temp, OLD_VERSION);
        CoopInstallLayout layout = CoopInstallLayout.ofInstallRoot(root.toFile());
        Path garbage = temp.resolve("garbage.zip");
        Files.writeString(garbage, "this is not a zip file");
        CoopUpdateCheck.ReleaseAsset asset = asset(NEW_VERSION, garbage);

        CoopUpdateInstaller.UpdateResult result = CoopUpdateInstaller.stage(
                layout, OLD_VERSION, asset, copyOf(garbage), null);

        assertFalse(result.ok());
        assertTrue(result.summary().contains("unpack"), result.summary());
        assertEquals(OLD_VERSION, liveVersion(root));
        assertFalse(Files.exists(root.resolve("mods/coop.new")));
    }

    @Test
    void aZipSlipArchiveIsRejectedAndTheLiveModStays(@TempDir Path temp) throws Exception {
        Path root = createInstall(temp, OLD_VERSION);
        CoopInstallLayout layout = CoopInstallLayout.ofInstallRoot(root.toFile());
        Path zip = temp.resolve("evil.zip");
        writeZip(zip, Map.of("coop/../../escape.txt", "bad"));
        CoopUpdateCheck.ReleaseAsset asset = asset(NEW_VERSION, zip);

        CoopUpdateInstaller.UpdateResult result = CoopUpdateInstaller.stage(
                layout, OLD_VERSION, asset, copyOf(zip), null);

        assertFalse(result.ok());
        assertEquals(OLD_VERSION, liveVersion(root));
        assertFalse(Files.exists(root.resolve("mods/escape.txt")));
        assertFalse(Files.exists(temp.resolve("escape.txt")));
        assertFalse(Files.exists(root.resolve("mods/coop.new")));
    }

    @Test
    void anOlderReleaseIsRefusedBeforeAnythingIsDownloaded(@TempDir Path temp) throws Exception {
        Path root = createInstall(temp, OLD_VERSION);
        CoopInstallLayout layout = CoopInstallLayout.ofInstallRoot(root.toFile());
        Path zip = writeReleaseZip(temp, "0.4.4");
        CoopUpdateCheck.ReleaseAsset asset = asset("0.4.4", zip);

        CoopUpdateInstaller.UpdateResult result = CoopUpdateInstaller.stage(layout, OLD_VERSION, asset,
                (url, agent, target, progress) -> {
                    throw new AssertionError("a refused plan must not download anything");
                }, null);

        assertFalse(result.ok());
        assertTrue(result.summary().contains("Refusing"), result.summary());
        assertFalse(Files.exists(root.resolve("mods/coop.new")));
        assertEquals(OLD_VERSION, liveVersion(root));
    }

    @Test
    void anAssetWithoutADigestIsRefused(@TempDir Path temp) throws Exception {
        Path root = createInstall(temp, OLD_VERSION);
        CoopInstallLayout layout = CoopInstallLayout.ofInstallRoot(root.toFile());
        CoopUpdateCheck.ReleaseAsset asset = new CoopUpdateCheck.ReleaseAsset(
                NEW_VERSION, "https://example.invalid", "https://example.invalid/coop.zip",
                "coop.zip", "");

        CoopUpdateInstaller.UpdateResult result = CoopUpdateInstaller.stage(layout, OLD_VERSION, asset,
                (url, agent, target, progress) -> {
                    throw new AssertionError("no digest must not download");
                }, null);

        assertFalse(result.ok());
        assertTrue(result.summary().contains("digest"), result.summary());
    }

    @Test
    void applyingASuccessfulStageSwapsFoldersAndKeepsTheBackup(@TempDir Path temp) throws Exception {
        Path root = createInstall(temp, OLD_VERSION);
        CoopInstallLayout layout = CoopInstallLayout.ofInstallRoot(root.toFile());
        Path zip = writeReleaseZip(temp, NEW_VERSION);
        assertTrue(stage(layout, zip, NEW_VERSION).ok());

        CoopUpdateInstaller.UpdateResult result = CoopUpdateInstaller.applyStaged(layout, null, CoopUpdateInstallerTest::move, () -> "");

        assertTrue(result.ok(), result.summary());
        assertEquals(NEW_VERSION, liveVersion(root));
        assertEquals("new-coop", Files.readString(root.resolve("mods/coop/jars/coop.jar")));
        Path backup = root.resolve("mods/coop.bak-" + OLD_VERSION);
        assertEquals(OLD_VERSION, modInfoVersion(backup));
        assertTrue(Files.isRegularFile(backup.resolve(CoopUpdateInstaller.BACKUP_MOD_INFO)));
        assertFalse(Files.exists(backup.resolve("mod_info.json")),
                "the backup must not look like a second coop mod to the game");
        assertEquals("old-coop", Files.readString(backup.resolve("jars/coop.jar")));
        assertFalse(Files.exists(root.resolve("mods/coop.new")));
        assertFalse(Files.exists(root.resolve("mods/coop/" + CoopUpdatePlan.MARKER_FILE)),
                "the marker belongs to the staged copy only");
        assertNotNull(result.backupDir());
        assertEquals(backup, result.backupDir());
    }

    @Test
    void aFailedSecondRenameRollsTheLiveFolderBack(@TempDir Path temp) throws Exception {
        Path root = createInstall(temp, OLD_VERSION);
        CoopInstallLayout layout = CoopInstallLayout.ofInstallRoot(root.toFile());
        Path zip = writeReleaseZip(temp, NEW_VERSION);
        assertTrue(stage(layout, zip, NEW_VERSION).ok());
        Path staging = root.resolve("mods/coop.new");

        CoopUpdateInstaller.Mover failing = (from, to) -> {
            if (from.equals(staging)) {
                throw new IOException("the new jar is locked by something");
            }
            move(from, to);
        };

        CoopUpdateInstaller.UpdateResult result =
                CoopUpdateInstaller.applyStaged(layout, null, failing, () -> "");

        assertFalse(result.ok());
        assertFalse(result.rollbackFailed(), "the backup move back should succeed");
        assertTrue(result.summary().contains("previous version was put back"), result.summary());
        assertEquals(OLD_VERSION, liveVersion(root), "the old mod is back in place");
        assertEquals("old-coop", Files.readString(root.resolve("mods/coop/jars/coop.jar")));
        assertTrue(Files.isDirectory(staging), "the staged folder stays for the next attempt");
        assertFalse(Files.exists(root.resolve("mods/coop.bak-" + OLD_VERSION)),
                "the backup was consumed by the rollback");
    }

    @Test
    void aStagedReleaseNotNewerThanTheLiveOneIsDiscarded(@TempDir Path temp) throws Exception {
        Path root = createInstall(temp, OLD_VERSION);
        CoopInstallLayout layout = CoopInstallLayout.ofInstallRoot(root.toFile());
        Path staging = root.resolve("mods/coop.new");
        Files.createDirectories(staging.resolve("jars"));
        Files.writeString(staging.resolve("mod_info.json"),
                "{\"id\":\"coop\",\"version\":\"0.4.0\"}");
        Files.writeString(staging.resolve(CoopUpdatePlan.MARKER_FILE),
                "{\"fromVersion\":\"0.4.5\",\"toVersion\":\"0.4.0\",\"sha256\":\""
                        + "0".repeat(64) + "\"}");

        CoopUpdateInstaller.UpdateResult result = CoopUpdateInstaller.applyStaged(layout, null, CoopUpdateInstallerTest::move, () -> "");

        assertFalse(result.ok());
        assertTrue(result.summary().contains("not newer"), result.summary());
        assertEquals(OLD_VERSION, liveVersion(root));
        assertFalse(Files.exists(staging), "a stale stage is removed");
        assertFalse(Files.exists(root.resolve("mods/coop.bak-" + OLD_VERSION)));
    }

    @Test
    void aStagedBuildOfTheSameVersionWithADifferentCommitIsInstalled(@TempDir Path temp)
            throws Exception {
        // Live defect: "The staged v0.6.0 is not newer than the installed v0.6.0; it was discarded"
        // while the banner said an update was available. Two builds of one version are different
        // programs; the commit in the jar manifest is what decides.
        Path root = createInstall(temp, OLD_VERSION);
        CoopInstallLayout layout = CoopInstallLayout.ofInstallRoot(root.toFile());
        writeJar(root.resolve("mods/coop/jars/coop.jar"), "aaaa1111");
        Path staging = root.resolve("mods/coop.new");
        stageFolder(staging, OLD_VERSION);
        writeJar(staging.resolve("jars/coop.jar"), "bbbb2222");
        Files.writeString(staging.resolve("mod_info.json"),
                "{\"id\":\"coop\",\"version\":\"" + OLD_VERSION + "\"}");
        Files.writeString(staging.resolve(CoopUpdatePlan.MARKER_FILE),
                "{\"fromVersion\":\"" + OLD_VERSION + "\",\"toVersion\":\"" + OLD_VERSION
                        + "\",\"sha256\":\"" + "0".repeat(64) + "\"}");

        CoopUpdateInstaller.UpdateResult result = CoopUpdateInstaller.applyStaged(layout, null, CoopUpdateInstallerTest::move, () -> "");

        assertTrue(result.ok(), result.summary());
        assertEquals(OLD_VERSION, liveVersion(root));
        assertEquals("bbbb2222", CoopBuildId.ofModFolder(root.resolve("mods/coop")),
                "the staged build is the one in place now");
        assertFalse(Files.exists(staging));
    }

    @Test
    void aStagedBuildOfTheSameVersionAndCommitIsDiscarded(@TempDir Path temp) throws Exception {
        Path root = createInstall(temp, OLD_VERSION);
        CoopInstallLayout layout = CoopInstallLayout.ofInstallRoot(root.toFile());
        writeJar(root.resolve("mods/coop/jars/coop.jar"), "aaaa1111");
        Path staging = root.resolve("mods/coop.new");
        stageFolder(staging, OLD_VERSION);
        writeJar(staging.resolve("jars/coop.jar"), "aaaa1111");
        Files.writeString(staging.resolve("mod_info.json"),
                "{\"id\":\"coop\",\"version\":\"" + OLD_VERSION + "\"}");
        Files.writeString(staging.resolve(CoopUpdatePlan.MARKER_FILE),
                "{\"fromVersion\":\"" + OLD_VERSION + "\",\"toVersion\":\"" + OLD_VERSION
                        + "\",\"sha256\":\"" + "0".repeat(64) + "\"}");

        CoopUpdateInstaller.UpdateResult result = CoopUpdateInstaller.applyStaged(layout, null, CoopUpdateInstallerTest::move, () -> "");

        assertFalse(result.ok());
        assertTrue(result.summary().contains("same build"), result.summary());
        assertEquals("aaaa1111", CoopBuildId.ofModFolder(root.resolve("mods/coop")));
        assertFalse(Files.exists(staging), "a stage that is the installed build is removed");
    }

    @Test
    void aFolderWindowsWillNotLetGoIsADeferralRatherThanAFailure(@TempDir Path temp)
            throws Exception {
        // Live defect: "Could not move the current mod folder aside ... access denied" while the
        // launcher or the game held a jar. The staging folder must survive for the next launcher
        // start (which runs before the launcher's own jars are open), and the live mod must stay.
        Path root = createInstall(temp, OLD_VERSION);
        CoopInstallLayout layout = CoopInstallLayout.ofInstallRoot(root.toFile());
        Path zip = writeReleaseZip(temp, NEW_VERSION);
        assertTrue(stage(layout, zip, NEW_VERSION).ok());
        Path staging = root.resolve("mods/coop.new");

        CoopUpdateInstaller.Mover locked = (from, to) -> {
            throw new java.nio.file.AccessDeniedException(from.toString());
        };

        CoopUpdateInstaller.UpdateResult result =
                CoopUpdateInstaller.applyStaged(layout, null, locked, () -> "");

        assertFalse(result.ok());
        assertTrue(result.accessDenied(), "the caller must be able to say 'close it and retry'");
        assertTrue(result.summary().contains("next launcher start"), result.summary());
        assertEquals(OLD_VERSION, liveVersion(root), "the live mod is untouched");
        assertTrue(Files.isDirectory(staging), "the staged update waits for the next start");
    }

    @Test
    void aStagedReleaseIsPromotedWhenTheLiveFolderIsGone(@TempDir Path temp) throws Exception {
        Path root = createInstall(temp, OLD_VERSION);
        CoopInstallLayout layout = CoopInstallLayout.ofInstallRoot(root.toFile());
        Path zip = writeReleaseZip(temp, NEW_VERSION);
        assertTrue(stage(layout, zip, NEW_VERSION).ok());
        deleteTree(root.resolve("mods/coop"));

        CoopUpdateInstaller.UpdateResult result = CoopUpdateInstaller.applyStaged(layout, null, CoopUpdateInstallerTest::move, () -> "");

        assertTrue(result.ok(), result.summary());
        assertEquals(NEW_VERSION, liveVersion(root));
        assertNull(result.backupDir());
    }

    @Test
    void installNowStagesAndSwapsInOneCall(@TempDir Path temp) throws Exception {
        Path root = createInstall(temp, OLD_VERSION);
        CoopInstallLayout layout = CoopInstallLayout.ofInstallRoot(root.toFile());
        Path zip = writeReleaseZip(temp, NEW_VERSION);

        CoopUpdateInstaller.UpdateResult result = CoopUpdateInstaller.installNow(
                layout, OLD_VERSION, asset(NEW_VERSION, zip), copyOf(zip), null, () -> "");

        assertTrue(result.ok(), result.summary());
        assertFalse(result.staged());
        assertEquals(NEW_VERSION, liveVersion(root));
        assertTrue(Files.isDirectory(root.resolve("mods/coop.bak-" + OLD_VERSION)));
    }

    @Test
    void applyPendingIsANoOpWhenNothingIsStaged(@TempDir Path temp) throws Exception {
        Path root = createInstall(temp, OLD_VERSION);
        CoopInstallLayout layout = CoopInstallLayout.ofInstallRoot(root.toFile());

        CoopUpdateInstaller.UpdateResult result = CoopUpdateInstaller.applyPending(layout, null);

        assertTrue(result.ok());
        assertFalse(result.staged());
        assertFalse(CoopUpdateInstaller.isStaged(layout));
        assertEquals(OLD_VERSION, liveVersion(root));
    }

    @Test
    void aStagingFolderWithoutAMarkerIsRemovedRatherThanSwapped(@TempDir Path temp) throws Exception {
        Path root = createInstall(temp, OLD_VERSION);
        CoopInstallLayout layout = CoopInstallLayout.ofInstallRoot(root.toFile());
        Path staging = root.resolve("mods/coop.new");
        Files.createDirectories(staging);
        Files.writeString(staging.resolve("mod_info.json"), "{\"id\":\"coop\",\"version\":\"0.4.6\"}");

        CoopUpdateInstaller.UpdateResult result = CoopUpdateInstaller.applyStaged(layout, null, CoopUpdateInstallerTest::move, () -> "");

        assertFalse(result.ok());
        assertTrue(result.summary().contains("incomplete"), result.summary());
        assertEquals(OLD_VERSION, liveVersion(root));
        assertFalse(Files.exists(staging));
    }

    // ---- fixtures -----------------------------------------------------------------------------

    private static CoopUpdateInstaller.UpdateResult stage(CoopInstallLayout layout, Path zip,
                                                           String version) throws Exception {
        return CoopUpdateInstaller.stage(layout, OLD_VERSION, asset(version, zip), copyOf(zip), null);
    }

    private static CoopUpdateCheck.ReleaseAsset asset(String version, Path zip) throws Exception {
        return new CoopUpdateCheck.ReleaseAsset(version,
                "https://example.invalid/releases/tag/v" + version,
                "https://example.invalid/coop-" + version + ".zip",
                "coop-" + version + ".zip", "sha256:" + sha256(zip));
    }

    private static CoopModInstaller.Downloader copyOf(Path zip) {
        return (url, agent, target, progress) ->
                Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING);
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var in = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static Path createInstall(Path temp, String version) throws IOException {
        Path root = temp.resolve("Starsector");
        Files.createDirectories(root.resolve("starsector-core"));
        Files.createDirectories(root.resolve("jre/bin"));
        Path mod = root.resolve("mods/coop");
        Files.createDirectories(mod.resolve("jars"));
        Files.writeString(root.resolve("starsector.exe"), "");
        Files.writeString(root.resolve("jre/bin/javaw.exe"), "");
        Files.writeString(root.resolve("vmparams"), STOCK_VMPARAMS, StandardCharsets.ISO_8859_1);
        Files.writeString(mod.resolve("mod_info.json"),
                "{\"id\":\"coop\",\"version\":\"" + version + "\",\"gameVersion\":\"0.98.5a-RC9\"}");
        Files.writeString(mod.resolve("jars/coop.jar"), "old-coop");
        Files.writeString(mod.resolve("jars/coop-forks.jar"), "old-forks");
        return root;
    }

    private static void stageFolder(Path staging, String version) throws IOException {
        Files.createDirectories(staging.resolve("jars"));
        Files.writeString(staging.resolve("jars/coop-forks.jar"), "staged-forks");
    }

    /** A minimal real jar carrying the build commit the launcher compares. */
    private static void writeJar(Path jar, String commit) throws IOException {
        Files.createDirectories(jar.getParent());
        java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue(CoopBuildId.MANIFEST_KEY, commit);
        try (java.util.jar.JarOutputStream out =
                     new java.util.jar.JarOutputStream(Files.newOutputStream(jar), manifest)) {
            out.putNextEntry(new java.util.zip.ZipEntry("placeholder.txt"));
            out.write("built".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
    }

    private static Path writeReleaseZip(Path temp, String version) throws IOException {
        Path zip = temp.resolve("coop-" + version + ".zip");
        writeZip(zip, Map.of(
                "coop/mod_info.json",
                "{\"id\":\"coop\",\"version\":\"" + version + "\",\"gameVersion\":\"0.98.5a-RC9\"}",
                "coop/jars/coop.jar", "new-coop",
                "coop/jars/coop-forks.jar", "new-forks"));
        return zip;
    }

    private static void writeZip(Path zipPath, Map<String, String> entries) throws IOException {
        try (OutputStream out = Files.newOutputStream(zipPath);
             ZipOutputStream zos = new ZipOutputStream(out)) {
            for (Map.Entry<String, String> item : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(item.getKey()));
                zos.write(item.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
    }

    private static String liveVersion(Path root) {
        return modVersionValue(root.resolve("mods/coop"));
    }

    private static String modInfoVersion(Path modDir) {
        return modVersionValue(modDir);
    }

    private static String modVersionValue(Path modDir) {
        try {
            Path file = modDir.resolve("mod_info.json");
            if (!Files.isRegularFile(file)) {
                file = modDir.resolve(CoopUpdateInstaller.BACKUP_MOD_INFO);
            }
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            int key = raw.indexOf("\"version\"");
            int start = raw.indexOf('"', raw.indexOf(':', key) + 1) + 1;
            int end = raw.indexOf('"', start);
            return start > 0 && end > start ? raw.substring(start, end) : "";
        } catch (IOException ex) {
            return "";
        }
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(from, to);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
