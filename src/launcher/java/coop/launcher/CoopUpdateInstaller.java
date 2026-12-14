package coop.launcher;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import org.apache.log4j.Logger;
import org.json.JSONObject;

/**
 * Download-and-install for a newer Starsector Coop release, safe to start while the game is running.
 *
 * <p>The install is a folder swap in three steps, so the live mod is never half-written:
 *
 * <ol>
 *   <li><b>Stage.</b> The release zip is downloaded into {@code mods/.coop-update}, checked against
 *       the SHA-256 digest GitHub publishes for the asset, and unpacked into {@code mods/coop.new}.
 *       A marker file inside that folder records both versions and the hash. Nothing in
 *       {@code mods/coop} is touched, which is what lets this run while Starsector holds the mod's
 *       jars open.</li>
 *   <li><b>Swap.</b> After the game exits (or immediately, from the button, when it is not
 *       running), {@code mods/coop} is renamed to {@code mods/coop.bak-<version>} and
 *       {@code mods/coop.new} to {@code mods/coop}.</li>
 *   <li><b>Roll back.</b> If the second rename fails, the backup is renamed back and the player is
 *       told the previous version is intact.</li>
 * </ol>
 *
 * <p>Every failure before the swap deletes the partial staging folder and leaves the live mod
 * untouched. A staging folder left behind by a launcher that was closed is finished by
 * {@link #applyPending} on the next start, so "install on exit" survives the launcher being closed
 * with the game.
 *
 * <p>Only the pure decisions live in {@link CoopUpdatePlan}; this class is the part that touches a
 * disk and is tested with temp installs and injected seams.
 */
public final class CoopUpdateInstaller {

    private static final Logger LOG = Logger.getLogger(CoopUpdateInstaller.class);

    /** Safety ceiling for a release zip (the current archive is a few MiB). */
    static final long MAX_ARCHIVE_BYTES = 128L * 1024L * 1024L;

    /**
     * The staged copy's {@code mod_info.json} is parked under this name until the swap. A staged
     * tree lives in {@code mods/coop.new}, and the game's mod scanner reads every
     * {@code mods/<folder>/mod_info.json}: leaving it in place would present two mods with the id
     * {@code coop} to a game started without the launcher.
     */
    static final String STAGED_MOD_INFO = "mod_info.json.staged";

    /**
     * The same rule for the backup: {@code mods/coop.bak-<version>/mod_info.json} would also be a
     * second mod with the id {@code coop} to the game's scanner. It is parked as
     * {@code mod_info.json.bak} and renamed back only if the swap has to be rolled back.
     */
    static final String BACKUP_MOD_INFO = "mod_info.json.bak";

    private static final int HASH_BUFFER = 32 * 1024;

    /** What a stage or swap did, in the shape the launcher's log and dialogs want. */
    public record UpdateResult(
            boolean ok,
            boolean staged,
            boolean accessDenied,
            boolean rollbackFailed,
            String fromVersion,
            String toVersion,
            Path backupDir,
            String summary,
            List<String> details) {
        public UpdateResult {
            fromVersion = fromVersion == null ? "" : fromVersion;
            toVersion = toVersion == null ? "" : toVersion;
            summary = summary == null ? "" : summary;
            details = details == null ? List.of() : List.copyOf(details);
        }

        static UpdateResult failed(String summary, List<String> details) {
            return new UpdateResult(false, false, false, false, "", "", null, summary, details);
        }
    }

    /** The rename seam: a test can make the second move fail and watch the rollback. */
    @FunctionalInterface
    interface Mover {
        void move(Path from, Path to) throws IOException;
    }

    private CoopUpdateInstaller() {
    }

    /**
     * The name of a running process that holds this mod folder's jars, or {@code ""}.
     *
     * <p>Only {@code starsector.exe} is probed: it is the one holder whose name is unambiguous. The
     * launcher's own lock cannot be detected this way (it is this very JVM), so a denied move is
     * handled as a deferral instead - see {@link #applyStaged}.
     */
    static String busyProcess() {
        try {
            // The launcher runs with -cp mods\coop\jars\*, so ITS OWN JVM holds every jar the swap
            // needs to rename. Windows refuses to rename a folder with an open file inside, and
            // elevation does not change that - the lock is the process, not the ACL.
            if (selfIsLauncher()) {
                return "the Coop Launcher itself";
            }
            return ProcessHandle.allProcesses()
                    .filter(p -> p.pid() != ProcessHandle.current().pid())
                    .map(ProcessHandle::info)
                    .map(ProcessHandle.Info::command)
                    .filter(java.util.Optional::isPresent)
                    .map(java.util.Optional::get)
                    .map(CoopUpdateInstaller::fileNameOf)
                    .filter(name -> name.equalsIgnoreCase("starsector.exe"))
                    .findFirst()
                    .orElse("");
        } catch (RuntimeException ex) {
            return "";
        }
    }

    /** True when this JVM is the launcher (its command line names the launcher's own jars). */
    static boolean selfIsLauncher() {
        try {
            String commandLine = ProcessHandle.current().info().commandLine().orElse("");
            if (commandLine.contains("coop-launcher.jar")) {
                return true;
            }
        } catch (RuntimeException ex) {
            // fall through to the class-path answer
        }
        String classPath = System.getProperty("java.class.path", "");
        return classPath.contains("coop-launcher.jar");
    }

    /**
     * Whether a move failure is "somebody holds the folder". Windows words this differently per
     * locale ("Access is denied", "Процесс не может получить доступ к файлу..."), and the Java
     * exception type is not always {@code AccessDeniedException}; the file being in use is what it
     * has always meant, so the text is matched as well as the type.
     */
    static boolean looksLikeInUse(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("access is denied") || lower.contains("доступ к файлу")
                || lower.contains("being used by another process")
                || lower.contains("используется другим процессом")
                || lower.contains("cannot access the file");
    }

    private static String fileNameOf(String command) {
        if (command == null) {
            return "";
        }
        int slash = Math.max(command.lastIndexOf('/'), command.lastIndexOf('\\'));
        return slash < 0 ? command.trim() : command.substring(slash + 1).trim();
    }

    /** True when {@code mods/coop.new} holds a complete staging folder for a later swap. */
    public static boolean isStaged(CoopInstallLayout layout) {
        if (layout == null) {
            return false;
        }
        Path staging = stagingDir(layout);
        return Files.isDirectory(staging) && Files.isRegularFile(staging.resolve(CoopUpdatePlan.MARKER_FILE));
    }

    /** The version staged in {@code mods/coop.new}, or {@code ""} when nothing is staged. */
    public static String stagedVersion(CoopInstallLayout layout) {
        if (!isStaged(layout)) {
            return "";
        }
        JSONObject marker = readMarker(stagingDir(layout).resolve(CoopUpdatePlan.MARKER_FILE));
        return marker == null ? "" : CoopUpdateCheck.normalise(marker.optString("toVersion", ""));
    }

    /**
     * Downloads {@code asset}, verifies its SHA-256 and unpacks it into {@code mods/coop.new}.
     * Blocking; call off the event dispatch thread. The live mod folder is not touched.
     */
    public static UpdateResult stage(CoopInstallLayout layout, String installedVersion,
                                     CoopUpdateCheck.ReleaseAsset asset,
                                     CoopModInstaller.ProgressListener progress) {
        return stage(layout, installedVersion, asset, CoopUpdateCheck.Channel.STABLE, progress);
    }

    /** Channel-aware stage; the channel decides what "newer" means for an {@code -exp.N} target. */
    public static UpdateResult stage(CoopInstallLayout layout, String installedVersion,
                                     CoopUpdateCheck.ReleaseAsset asset,
                                     CoopUpdateCheck.Channel channel,
                                     CoopModInstaller.ProgressListener progress) {
        return stage(layout, installedVersion, asset, channel, CoopModInstaller::downloadHttps,
                progress);
    }

    static UpdateResult stage(CoopInstallLayout layout, String installedVersion,
                              CoopUpdateCheck.ReleaseAsset asset,
                              CoopModInstaller.Downloader downloader,
                              CoopModInstaller.ProgressListener progress) {
        return stage(layout, installedVersion, asset, CoopUpdateCheck.Channel.STABLE, downloader,
                progress);
    }

    static UpdateResult stage(CoopInstallLayout layout, String installedVersion,
                              CoopUpdateCheck.ReleaseAsset asset,
                              CoopUpdateCheck.Channel channel,
                              CoopModInstaller.Downloader downloader,
                              CoopModInstaller.ProgressListener progress) {
        Objects.requireNonNull(layout, "layout");
        Objects.requireNonNull(downloader, "downloader");
        CoopModInstaller.ProgressListener listener = progress == null ? (s, p) -> { } : progress;
        List<String> details = new ArrayList<>();
        if (asset == null || asset.zipUrl().isEmpty()) {
            String message = "No downloadable Starsector Coop release was found on GitHub.";
            details.add(message);
            return UpdateResult.failed(message, details);
        }

        CoopUpdatePlan.Result planned = CoopUpdatePlan.forInstall(layout.modRoot().toPath(),
                installedVersion, asset.version(), asset.digest(), channel);
        if (!planned.ok()) {
            details.add(planned.message());
            LOG.warn("Refusing to stage an update: " + planned.message());
            return new UpdateResult(false, false, false, false, "", "", null,
                    planned.message(), details);
        }
        CoopUpdatePlan.Plan plan = planned.plan();

        String already = stagedVersion(layout);
        if (!already.isEmpty() && already.equals(plan.toVersion())) {
            details.add("v" + plan.toVersion() + " is already staged in " + plan.stagingDir() + ".");
            return new UpdateResult(true, true, false, false, plan.fromVersion(), plan.toVersion(),
                    null, "Update v" + plan.toVersion() + " is already downloaded; it will be"
                    + " installed when Starsector exits.", details);
        }

        listener.onProgress("Downloading " + asset.assetName() + "...", 0);
        Path zip = plan.downloadFile();
        try {
            // Start from an empty scratch directory: a zip or half-unpacked folder from an earlier
            // attempt must not be mistaken for this one.
            sweep(plan.tempDir());
            deleteTree(plan.stagingDir());
            Files.createDirectories(plan.tempDir());
            downloader.download(asset.zipUrl(), userAgent(installedVersion), zip, listener);
        } catch (AccessDeniedException ex) {
            sweep(plan.tempDir());
            String message = "Windows denied write access to " + plan.modsRoot() + ".";
            details.add(message);
            LOG.warn(message, ex);
            return new UpdateResult(false, false, true, false, plan.fromVersion(), plan.toVersion(),
                    null, message, details);
        } catch (IOException | RuntimeException ex) {
            sweep(plan.tempDir());
            String message = "Download failed: " + describe(ex);
            details.add(message);
            LOG.warn(message, ex);
            return new UpdateResult(false, false, false, false, plan.fromVersion(), plan.toVersion(),
                    null, message, details);
        }

        try {
            long size = Files.size(zip);
            details.add("Downloaded " + asset.assetName() + " (" + size + " bytes).");
            if (size > MAX_ARCHIVE_BYTES) {
                throw new IOException("Archive exceeds the safety limit (" + size + " bytes).");
            }
            listener.onProgress("Checking SHA-256...", -1);
            String actual = sha256(zip);
            if (!actual.equals(plan.sha256())) {
                details.add("SHA-256 mismatch: expected " + plan.sha256() + ", got " + actual + ".");
                throw new DigestMismatch("The downloaded archive failed its SHA-256 check"
                        + " (expected " + plan.sha256() + ", got " + actual + ").");
            }
            details.add("SHA-256 verified (" + plan.sha256() + ").");

            listener.onProgress("Extracting mod files...", -1);
            CoopModInstaller.ExtractOutcome extracted =
                    CoopModInstaller.extractArchive(zip, plan.stagingDir());
            details.add("Extracted " + extracted.filesExtracted() + " files to "
                    + plan.stagingDir().getFileName() + ".");

            String archiveVersion = CoopInstallCheck.readModInfoVersion(
                    plan.stagingDir().resolve("mod_info.json").toFile());
            if (archiveVersion == null || archiveVersion.isBlank()) {
                throw new IOException("The archive has no mod_info.json version.");
            }
            String normalised = CoopUpdateCheck.normalise(archiveVersion);
            if (CoopUpdateCheck.compare(normalised, plan.fromVersion()) < 0) {
                throw new IOException("The archive contains v" + normalised
                        + ", which is older than the installed v" + plan.fromVersion() + ".");
            }
            details.add("Archive reports v" + normalised + ".");
            // Park the staged mod_info. While the new tree sits in mods/coop.new, the game's own
            // mod scanner must not find a second mod with id "coop"; the apply step renames it back
            // immediately before the swap.
            Files.move(plan.stagingDir().resolve("mod_info.json"),
                    plan.stagingDir().resolve(STAGED_MOD_INFO),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            writeMarker(plan, asset);
        } catch (DigestMismatch ex) {
            deleteQuietly(zip);
            deleteTree(plan.stagingDir());
            sweep(plan.tempDir());
            details.add(ex.getMessage());
            LOG.warn(ex.getMessage());
            return new UpdateResult(false, false, false, false, plan.fromVersion(), plan.toVersion(),
                    null, ex.getMessage() + " Nothing was installed; the mod is unchanged.", details);
        } catch (AccessDeniedException ex) {
            deleteQuietly(zip);
            deleteTree(plan.stagingDir());
            sweep(plan.tempDir());
            String message = "Windows denied write access while unpacking into " + plan.stagingDir() + ".";
            details.add(message);
            LOG.warn(message, ex);
            return new UpdateResult(false, false, true, false, plan.fromVersion(), plan.toVersion(),
                    null, message, details);
        } catch (IOException | RuntimeException ex) {
            deleteQuietly(zip);
            deleteTree(plan.stagingDir());
            sweep(plan.tempDir());
            String message = "Could not unpack the downloaded archive: " + describe(ex);
            details.add(message);
            LOG.warn(message, ex);
            return new UpdateResult(false, false, false, false, plan.fromVersion(), plan.toVersion(),
                    null, message + " The mod is unchanged.", details);
        }

        deleteQuietly(zip);
        sweep(plan.tempDir());
        return new UpdateResult(true, true, false, false, plan.fromVersion(), plan.toVersion(),
                null, "Update v" + plan.toVersion() + " downloaded and verified; it will be"
                + " installed when Starsector exits.", details);
    }

    /**
     * Swaps a staged {@code mods/coop.new} into place, keeping the old folder as
     * {@code coop.bak-<version>}. Safe to call when nothing is staged (returns ok).
     */
    public static UpdateResult applyStaged(CoopInstallLayout layout,
                                           CoopModInstaller.ProgressListener progress) {
        return applyStaged(layout, progress, CoopUpdateInstaller::moveReplace,
                CoopUpdateInstaller::busyProcess);
    }

    /** The holder probe: a test supplies an empty one so a machine that happens to run the game
     * does not decide whether the install logic is correct. */
    @FunctionalInterface
    interface BusyProbe {
        String busy();
    }

    static UpdateResult applyStaged(CoopInstallLayout layout,
                                    CoopModInstaller.ProgressListener progress,
                                    Mover mover) {
        return applyStaged(layout, progress, mover, () -> "");
    }

    static UpdateResult applyStaged(CoopInstallLayout layout,
                                    CoopModInstaller.ProgressListener progress,
                                    Mover mover, BusyProbe probe) {
        Objects.requireNonNull(layout, "layout");
        Objects.requireNonNull(mover, "mover");
        CoopModInstaller.ProgressListener listener = progress == null ? (s, p) -> { } : progress;
        List<String> details = new ArrayList<>();
        Path modDir = layout.modRoot().toPath();
        Path staging = stagingDir(layout);
        if (!Files.isDirectory(staging)) {
            return new UpdateResult(true, false, false, false, "", "", null,
                    "No staged update to install.", details);
        }

        JSONObject marker = readMarker(staging.resolve(CoopUpdatePlan.MARKER_FILE));
        if (marker == null) {
            deleteTree(staging);
            sweep(tempDir(layout));
            String message = "The staged update was incomplete and has been removed;"
                    + " the mod is unchanged.";
            details.add(message);
            return new UpdateResult(false, false, false, false, "", "", null, message, details);
        }

        String toVersion = CoopUpdateCheck.normalise(marker.optString("toVersion", ""));
        String markerFrom = CoopUpdateCheck.normalise(marker.optString("fromVersion", ""));
        String liveVersion = readLiveVersion(layout);
        if (liveVersion.isEmpty()) {
            liveVersion = markerFrom;
        }
        if (toVersion.isEmpty()) {
            deleteTree(staging);
            sweep(tempDir(layout));
            String message = "The staged update has no version in its marker and has been removed.";
            details.add(message);
            return new UpdateResult(false, false, false, false, "", "", null, message, details);
        }
        boolean liveExists = Files.isDirectory(modDir);
        boolean older = liveExists && !liveVersion.isEmpty()
                && CoopUpdateCheck.compare(toVersion, liveVersion) < 0;
        boolean sameVersion = liveExists && !liveVersion.isEmpty()
                && CoopUpdateCheck.compare(toVersion, liveVersion) == 0;
        String liveCommit = liveExists ? CoopBuildId.ofModFolder(modDir) : "";
        String stagedCommit = CoopBuildId.ofModFolder(staging);
        // Same version string is not the same program: two builds of 0.6.0 differ, and the launcher
        // used to discard a legitimately newer staged build because the version matched ("The staged
        // v0.6.0 is not newer than the installed v0.6.0; it was discarded" while the banner said an
        // update was available). The commit decides; an unreadable commit never counts as "different".
        boolean sameBuild = sameVersion
                && (liveCommit.isEmpty() || stagedCommit.isEmpty() || liveCommit.equals(stagedCommit));
        if (older || sameBuild) {
            deleteTree(staging);
            sweep(tempDir(layout));
            String message = older
                    ? "The staged v" + toVersion + " is not newer than the installed v" + liveVersion
                            + " (older version); it was discarded and the mod is unchanged."
                    : "The staged v" + toVersion + " is not newer than the installed v" + liveVersion
                            + " (same build, commit " + (liveCommit.isEmpty() ? "unknown" : liveCommit)
                            + "); it was discarded and the mod is unchanged.";
            details.add(message);
            LOG.warn(message);
            return new UpdateResult(false, false, false, false, liveVersion, toVersion, null,
                    message, details);
        }
        if (sameVersion) {
            details.add("Same version v" + toVersion + " but a different build (installed "
                    + (liveCommit.isEmpty() ? "unknown" : liveCommit) + ", staged "
                    + (stagedCommit.isEmpty() ? "unknown" : stagedCommit) + "): installing.");
            LOG.info(details.get(details.size() - 1));
        }

        Path modInfo = staging.resolve("mod_info.json");
        Path parkedModInfo = staging.resolve(STAGED_MOD_INFO);
        if (!Files.isRegularFile(modInfo)) {
            if (!Files.isRegularFile(parkedModInfo)) {
                deleteTree(staging);
                sweep(tempDir(layout));
                String message = "The staged update has no mod_info.json and has been removed;"
                        + " the mod is unchanged.";
                details.add(message);
                return new UpdateResult(false, false, false, false, liveVersion, toVersion, null,
                        message, details);
            }
            try {
                Files.move(parkedModInfo, modInfo,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException | RuntimeException ex) {
                String message = "Could not restore the staged mod_info.json: " + describe(ex)
                        + ". The mod is unchanged.";
                details.add(message);
                LOG.warn(message, ex);
                return new UpdateResult(false, true, ex instanceof AccessDeniedException, false,
                        liveVersion, toVersion, null, message, details);
            }
        }

        // Preflight (live defect: "Could not move the current mod folder aside ... access denied"):
        // a running starsector.exe holds the coop jars and the move fails with a raw Windows error.
        // Say what is running instead, keep the staging folder, and let the next launcher start - the
        // path that runs before the launcher's own jars are open - finish the swap.
        String busy = probe == null ? "" : probe.busy();
        if (!busy.isEmpty()) {
            String message = "The update is downloaded, but " + busy + " is still running."
                    + " Nothing was changed: close it and start the Coop Launcher again, and the"
                    + " update installs before the game window opens.";
            details.add(message);
            LOG.warn(message);
            boolean selfHold = busy.contains("Launcher");
            return new UpdateResult(false, true, selfHold, false, liveVersion, toVersion, null,
                    message, details);
        }

        Path backup = liveExists ? uniqueBackup(modDir.resolveSibling(
                modDir.getFileName() + CoopUpdatePlan.BACKUP_PREFIX
                        + CoopUpdatePlan.safeVersion(liveVersion))) : null;
        if (liveExists) {
            listener.onProgress("Backing up the current mod...", -1);
            try {
                mover.move(modDir, backup);
                details.add("Backed up " + modDir.getFileName() + " to " + backup.getFileName() + ".");
                parkBackupModInfo(backup);
            } catch (IOException | RuntimeException ex) {
                // If the move itself succeeded but parking did not, put the folder back before
                // reporting: a backup that still looks like a mod is worse than no backup.
                boolean restored = true;
                if (Files.isDirectory(backup) && !Files.isDirectory(modDir)) {
                    try {
                        unparkBackupModInfo(backup);
                        mover.move(backup, modDir);
                    } catch (IOException | RuntimeException undo) {
                        restored = false;
                        LOG.error("Could not undo the half-made backup " + backup, undo);
                    }
                }
                boolean held = ex instanceof AccessDeniedException
                        || looksLikeInUse(describe(ex));
                String message = held && restored
                        ? "Windows would not let the launcher move " + modDir.getFileName()
                                + " aside: the folder is still open (the Coop Launcher itself, or a"
                                + " game/antivirus holding a jar). Nothing was changed - the update"
                                + " installs on the next launcher start, before the window opens."
                        : "Could not move the current mod folder aside: " + describe(ex)
                        + (restored ? ". Nothing was changed."
                        : ". The current version is intact in " + backup
                                + "; rename it back to " + modDir.getFileName() + " by hand.");
                details.add(message);
                LOG.warn(message, ex);
                return new UpdateResult(false, true, ex instanceof AccessDeniedException,
                        !restored, liveVersion, toVersion, restored ? null : backup, message, details);
            }
        }

        listener.onProgress("Installing v" + toVersion + "...", -1);
        try {
            mover.move(staging, modDir);
        } catch (IOException | RuntimeException ex) {
            String recovery;
            boolean rollbackFailed = false;
            if (liveExists) {
                try {
                    unparkBackupModInfo(backup);
                    mover.move(backup, modDir);
                    recovery = "The previous version was put back.";
                } catch (IOException | RuntimeException rollback) {
                    rollbackFailed = true;
                    recovery = "ROLLBACK FAILED: the previous version is intact in "
                            + backup + ". Rename it back to " + modDir.getFileName() + " by hand.";
                    LOG.error("Rollback failed for " + modDir, rollback);
                }
            } else {
                recovery = "Nothing was in place before, so nothing was lost.";
            }
            String message = "Install failed: " + describe(ex) + ". " + recovery;
            details.add(message);
            LOG.warn(message, ex);
            return new UpdateResult(false, true, ex instanceof AccessDeniedException, rollbackFailed,
                    liveVersion, toVersion, backup, message, details);
        }

        deleteQuietly(modDir.resolve(CoopUpdatePlan.MARKER_FILE));
        sweep(tempDir(layout));
        details.add("Renamed " + modDir.getFileName() + ".new to " + modDir.getFileName() + ".");

        CoopInstallFixer.Result vm = CoopInstallFixer.apply(layout, CoopInstallFixer.Target.VMPARAMS);
        CoopInstallFixer.Result enabled =
                CoopInstallFixer.apply(layout, CoopInstallFixer.Target.ENABLED_MODS);
        details.add(vm.message());
        details.add(enabled.message());
        boolean denied = vm.accessDenied() || enabled.accessDenied();
        String kept = backup == null ? "" : " (previous version kept in " + backup.getFileName() + ")";
        String summary = "Installed Starsector Coop v" + toVersion + kept + ".";
        if (denied) {
            summary += " Windows denied one of the install-file edits; run the launcher as"
                    + " administrator to finish configuring vmparams / enabled_mods.json.";
        }
        listener.onProgress("Installed v" + toVersion, 100);
        // The swap itself succeeded; a denied vmparams/enabled_mods edit is reported through the
        // accessDenied flag because the new build is already in place and must not look uninstalled.
        return new UpdateResult(true, false, denied, false, liveVersion, toVersion, backup,
                summary, details);
    }

    /**
     * Finishes a stage left behind by an earlier launcher run. Called at startup so an update that
     * was downloaded before the launcher was closed is not stranded as {@code coop.new}.
     */
    public static UpdateResult applyPending(CoopInstallLayout layout,
                                            CoopModInstaller.ProgressListener progress) {
        if (!isStaged(layout)) {
            return new UpdateResult(true, false, false, false, "", "", null,
                    "No staged update to install.", List.of());
        }
        return applyStaged(layout, progress);
    }

    /**
     * Stage and swap in one call, for the "Update now" button when the game is not running. The
     * previous folder is still kept as {@code coop.bak-<version>}.
     */
    public static UpdateResult installNow(CoopInstallLayout layout, String installedVersion,
                                          CoopUpdateCheck.ReleaseAsset asset,
                                          CoopModInstaller.ProgressListener progress) {
        return installNow(layout, installedVersion, asset, CoopUpdateCheck.Channel.STABLE,
                progress);
    }

    /** Channel-aware immediate install (stage + swap), used by "Update now". */
    public static UpdateResult installNow(CoopInstallLayout layout, String installedVersion,
                                          CoopUpdateCheck.ReleaseAsset asset,
                                          CoopUpdateCheck.Channel channel,
                                          CoopModInstaller.ProgressListener progress) {
        return installNow(layout, installedVersion, asset, channel, CoopModInstaller::downloadHttps,
                progress);
    }

    static UpdateResult installNow(CoopInstallLayout layout, String installedVersion,
                                   CoopUpdateCheck.ReleaseAsset asset,
                                   CoopModInstaller.Downloader downloader,
                                   CoopModInstaller.ProgressListener progress) {
        return installNow(layout, installedVersion, asset, CoopUpdateCheck.Channel.STABLE,
                downloader, progress);
    }

    static UpdateResult installNow(CoopInstallLayout layout, String installedVersion,
                                   CoopUpdateCheck.ReleaseAsset asset,
                                   CoopUpdateCheck.Channel channel,
                                   CoopModInstaller.Downloader downloader,
                                   CoopModInstaller.ProgressListener progress) {
        return installNow(layout, installedVersion, asset, channel, downloader, progress,
                CoopUpdateInstaller::busyProcess);
    }

    static UpdateResult installNow(CoopInstallLayout layout, String installedVersion,
                                   CoopUpdateCheck.ReleaseAsset asset,
                                   CoopModInstaller.Downloader downloader,
                                   CoopModInstaller.ProgressListener progress, BusyProbe probe) {
        return installNow(layout, installedVersion, asset, CoopUpdateCheck.Channel.STABLE,
                downloader, progress, probe);
    }

    static UpdateResult installNow(CoopInstallLayout layout, String installedVersion,
                                   CoopUpdateCheck.ReleaseAsset asset,
                                   CoopUpdateCheck.Channel channel,
                                   CoopModInstaller.Downloader downloader,
                                   CoopModInstaller.ProgressListener progress, BusyProbe probe) {
        UpdateResult staged = stage(layout, installedVersion, asset, channel, downloader, progress);
        if (!staged.ok()) {
            return staged;
        }
        UpdateResult applied = applyStaged(layout, progress, CoopUpdateInstaller::moveReplace, probe);
        List<String> details = new ArrayList<>(staged.details());
        details.addAll(applied.details());
        return new UpdateResult(applied.ok(), applied.staged(), applied.accessDenied(),
                applied.rollbackFailed(), applied.fromVersion(), applied.toVersion(),
                applied.backupDir(), applied.summary(), details);
    }

    /** Downloads to a caller-provided seam; the real one is {@link CoopModInstaller#downloadHttps}. */
    static Path stagingDir(CoopInstallLayout layout) {
        Path modDir = layout.modRoot().toPath();
        return modDir.resolveSibling(modDir.getFileName() + CoopUpdatePlan.STAGING_SUFFIX);
    }

    private static Path tempDir(CoopInstallLayout layout) {
        Path parent = layout.modRoot().toPath().getParent();
        return parent == null ? layout.modRoot().toPath().resolve(CoopUpdatePlan.TEMP_DIR)
                : parent.resolve(CoopUpdatePlan.TEMP_DIR);
    }

    private static String readLiveVersion(CoopInstallLayout layout) {
        String raw = CoopInstallCheck.readModInfoVersion(layout.modInfo());
        return raw == null ? "" : CoopUpdateCheck.normalise(raw);
    }

    private static void writeMarker(CoopUpdatePlan.Plan plan, CoopUpdateCheck.ReleaseAsset asset)
            throws IOException {
        String text;
        try {
            JSONObject json = new JSONObject();
            json.put("fromVersion", plan.fromVersion());
            json.put("toVersion", plan.toVersion());
            json.put("sha256", plan.sha256());
            json.put("assetName", asset == null ? "" : asset.assetName());
            json.put("stagedAt", Instant.now().toString());
            text = json.toString();
        } catch (Exception ex) {
            // org.json in starsector-core throws a checked JSONException, so this has to be broad.
            throw new IOException("Could not write the update marker", ex);
        }
        CoopAtomicFiles.writeAtomically(plan.stagingDir().resolve(CoopUpdatePlan.MARKER_FILE),
                text.getBytes(StandardCharsets.UTF_8));
    }

    private static JSONObject readMarker(Path marker) {
        try {
            if (!Files.isRegularFile(marker)) {
                return null;
            }
            return new JSONObject(Files.readString(marker, StandardCharsets.UTF_8));
        } catch (Exception ex) {
            LOG.warn("Unreadable update marker " + marker + ": " + describe(ex));
            return null;
        }
    }

    /** Hides the backup folder from the game's mod scanner (see {@link #BACKUP_MOD_INFO}). */
    private static void parkBackupModInfo(Path backup) throws IOException {
        Path modInfo = backup.resolve("mod_info.json");
        if (!Files.isRegularFile(modInfo)) {
            return;
        }
        Files.move(modInfo, backup.resolve(BACKUP_MOD_INFO),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /** Puts the backup's mod_info back before the folder is renamed into place again. */
    private static void unparkBackupModInfo(Path backup) throws IOException {
        Path parked = backup.resolve(BACKUP_MOD_INFO);
        if (!Files.isRegularFile(parked)) {
            return;
        }
        Files.move(parked, backup.resolve("mod_info.json"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private static Path uniqueBackup(Path desired) {
        if (!Files.exists(desired)) {
            return desired;
        }
        for (int index = 2; index < 100; index++) {
            Path candidate = desired.resolveSibling(desired.getFileName() + "-" + index);
            if (!Files.exists(candidate)) {
                return candidate;
            }
        }
        return desired.resolveSibling(desired.getFileName() + "-" + System.nanoTime());
    }

    private static void moveReplace(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(from, to);
        }
    }

    private static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IOException("SHA-256 is unavailable in this JVM", ex);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[HASH_BUFFER];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String userAgent(String installedVersion) {
        String version = installedVersion == null || installedVersion.isBlank()
                ? "dev" : installedVersion.trim();
        return "starsector-coop-launcher/" + version;
    }

    /** Removes every child of {@code dir} but keeps the directory itself (best effort). */
    private static void sweep(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> children = Files.list(dir)) {
            for (Path child : children.toList()) {
                deleteTree(child);
            }
        } catch (IOException | RuntimeException ignored) {
            // Best effort: a leftover scratch file is harmless and gets overwritten next time.
        }
    }

    private static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Best effort; the caller reports the real failure that led here.
                }
            });
        } catch (IOException | RuntimeException ignored) {
            // Same: never let cleanup hide the outcome that matters.
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Best effort.
        }
    }

    private static String describe(Throwable ex) {
        String message = ex.getMessage();
        if (message == null || message.isBlank()) {
            return ex.getClass().getSimpleName();
        }
        String trimmed = message.trim();
        return trimmed.length() > 160 ? trimmed.substring(0, 157) + "..." : trimmed;
    }

    /** Distinct so the SHA mismatch can be reported without matching every other IOException. */
    private static final class DigestMismatch extends IOException {
        DigestMismatch(String message) {
            super(message);
        }
    }
}
