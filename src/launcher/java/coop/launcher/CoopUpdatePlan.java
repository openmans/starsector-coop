package coop.launcher;

import java.nio.file.Path;
import java.util.Locale;

/**
 * Where a staged update lives and whether installing it is allowed. Pure: no disk is touched here.
 *
 * <p>An update is a folder swap, not an in-place overwrite: the release zip is unpacked into a
 * sibling {@code coop.new}, and only after the game exits is it renamed over {@code coop}, with the
 * previous folder kept as {@code coop.bak-<installed version>}. That is what makes a failed install
 * reversible - the live mod folder is never half-written. This class decides the three paths and
 * refuses a swap that must not happen (a release older than what is installed, an asset without a
 * SHA-256 digest, a version that cannot be read).
 *
 * <p>The rules are deliberately conservative in one direction: a missing digest is a refusal, not a
 * warning. A launcher that downloads and runs an unverified archive because GitHub omitted a field
 * would be a worse neighbour than one that says "update by hand" and stays put.
 */
public final class CoopUpdatePlan {

    /** Suffix of the folder the new release is unpacked into: {@code coop.new}. */
    public static final String STAGING_SUFFIX = ".new";

    /** Prefix of the folder the current release is kept in: {@code coop.bak-0.4.6}. */
    public static final String BACKUP_PREFIX = ".bak-";

    /** Marker written inside the staging folder so a later launcher start can finish the swap. */
    public static final String MARKER_FILE = ".coop-update.json";

    /** Scratch directory next to the mod folder (not the system temp): {@code mods/.coop-update}. */
    public static final String TEMP_DIR = ".coop-update";

    /** Why a plan was refused. {@link #NONE} means it was not. */
    public enum Problem {
        NONE,
        /** No mod folder path was supplied, or it has no parent directory. */
        NO_MOD_FOLDER,
        /** The release does not name a parseable version. */
        TARGET_VERSION_MISSING,
        /** The installed version could not be read, so "newer" cannot be decided. */
        INSTALLED_VERSION_UNKNOWN,
        /** The release is older than what is installed: never downgrade by accident. */
        OLDER_VERSION,
        /** The release is the version that is already installed. */
        NOT_NEWER,
        /** GitHub published no {@code digest} for the asset. */
        DIGEST_MISSING,
        /** The digest is present but is not an SHA-256 hex string. */
        DIGEST_MALFORMED
    }

    /**
     * The three paths of one update and the versions it moves between.
     *
     * @param modDir       the live mod folder, for example {@code <install>/mods/coop}
     * @param stagingDir   the unpacked new release, {@code <install>/mods/coop.new}
     * @param backupDir    where the live folder is moved, {@code <install>/mods/coop.bak-0.4.6}
     * @param fromVersion  the installed (normalised) version
     * @param toVersion    the release (normalised) version
     * @param sha256       the expected archive hash, 64 lowercase hex characters
     */
    public record Plan(Path modDir, Path stagingDir, Path backupDir,
                       String fromVersion, String toVersion, String sha256) {
        public Plan {
            if (modDir == null || stagingDir == null || backupDir == null) {
                throw new IllegalArgumentException("an update plan needs three paths");
            }
            fromVersion = fromVersion == null ? "" : fromVersion;
            toVersion = toVersion == null ? "" : toVersion;
            sha256 = sha256 == null ? "" : sha256;
        }

        /** The {@code mods} folder all three paths live in. */
        public Path modsRoot() {
            return modDir.getParent();
        }

        /** Scratch directory for the downloaded zip, next to the mod folder. */
        public Path tempDir() {
            return modsRoot().resolve(TEMP_DIR);
        }

        /** Where this plan's release zip is downloaded before it is unpacked. */
        public Path downloadFile() {
            return tempDir().resolve("coop-" + safeVersion(toVersion) + ".zip");
        }
    }

    /**
     * A plan, or the reason there is none. {@link #ok()} is the single question a caller needs.
     */
    public record Result(Plan plan, Problem problem, String message) {
        public Result {
            problem = problem == null ? Problem.NONE : problem;
            message = message == null ? "" : message;
        }

        public boolean ok() {
            return plan != null && problem == Problem.NONE;
        }

        static Result reject(Problem problem, String message) {
            return new Result(null, problem, message);
        }
    }

    private CoopUpdatePlan() {
    }

    /**
     * Plans an update of {@code modDir} from {@code installedVersion} to {@code targetVersion}.
     *
     * <p>Refused when the release is not strictly newer, when either version is unusable, or when
     * {@code digest} is not a valid SHA-256. The caller may therefore treat a plan as consent.
     *
     * @param modDir          the live mod folder
     * @param installedVersion the version currently in {@code modDir}
     * @param targetVersion    the release tag or version
     * @param digest           GitHub's asset {@code digest} ({@code sha256:<hex>} or bare hex)
     */
    public static Result forInstall(Path modDir, String installedVersion,
                                    String targetVersion, String digest) {
        return forInstall(modDir, installedVersion, targetVersion, digest,
                CoopUpdateCheck.Channel.STABLE);
    }

    /**
     * Channel-aware plan. The digest and strictly-newer checks are unchanged; only the ordering
     * understands the experimental channel, where {@code -exp.5} is newer than {@code -exp.4} of
     * the same number and a final release promotes that exp line.
     */
    static Result forInstall(Path modDir, String installedVersion,
                             String targetVersion, String digest,
                             CoopUpdateCheck.Channel channel) {
        CoopUpdateCheck.Channel targetChannel =
                channel == null ? CoopUpdateCheck.Channel.STABLE : channel;
        if (modDir == null || modDir.getFileName() == null || modDir.getParent() == null) {
            return Result.reject(Problem.NO_MOD_FOLDER,
                    "No mod folder to update; choose the Starsector folder first.");
        }
        String target = CoopUpdateCheck.normalise(targetVersion);
        if (target.isEmpty()) {
            return Result.reject(Problem.TARGET_VERSION_MISSING,
                    "The GitHub release has no usable version tag.");
        }
        String installed = CoopUpdateCheck.normalise(installedVersion);
        if (installed.isEmpty()) {
            return Result.reject(Problem.INSTALLED_VERSION_UNKNOWN,
                    "The installed Starsector Coop version could not be read; refusing to replace"
                            + " the mod folder blindly.");
        }
        int order = CoopUpdateCheck.compareRelease(targetVersion, installedVersion, targetChannel);
        if (order < 0) {
            return Result.reject(Problem.OLDER_VERSION,
                    "Refusing to install v" + target + " over the newer installed v" + installed + ".");
        }
        if (order == 0) {
            return Result.reject(Problem.NOT_NEWER,
                    "v" + target + " is already installed.");
        }
        String sha256 = parseSha256(digest);
        if (sha256.isEmpty()) {
            boolean missing = digest == null || digest.trim().isEmpty();
            return Result.reject(missing ? Problem.DIGEST_MISSING : Problem.DIGEST_MALFORMED,
                    missing
                            ? "GitHub published no SHA-256 digest for this release asset; refusing to"
                                    + " install an unverified archive."
                            : "The release asset's SHA-256 digest is malformed: " + digest);
        }
        String name = modDir.getFileName().toString();
        Path staging = modDir.resolveSibling(name + STAGING_SUFFIX);
        Path backup = modDir.resolveSibling(name + BACKUP_PREFIX + safeVersion(installed));
        return new Result(new Plan(modDir, staging, backup, installed, target, sha256), Problem.NONE, "");
    }

    /**
     * GitHub's asset {@code digest} as lowercase hex, or {@code ""} when it is not SHA-256.
     *
     * <p>Accepts {@code sha256:<64 hex>} (the shape the REST API documents) and a bare 64-character
     * hex string (the shape a person pastes from {@code sha256sum}). Any other algorithm prefix is a
     * refusal: a digest in a hash we cannot check is not a check.
     */
    static String parseSha256(String digest) {
        if (digest == null) {
            return "";
        }
        String value = digest.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return "";
        }
        int colon = value.indexOf(':');
        if (colon >= 0) {
            String algorithm = value.substring(0, colon).trim();
            if (!"sha256".equals(algorithm)) {
                return "";
            }
            value = value.substring(colon + 1).trim();
        }
        if (value.length() != 64) {
            return "";
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                return "";
            }
        }
        return value;
    }

    /** A version as a Windows-safe folder suffix; anything outside {@code [A-Za-z0-9._-]} becomes '-'. */
    static String safeVersion(String version) {
        String value = version == null ? "" : version.trim();
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean keep = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z') || c == '.' || c == '-' || c == '_';
            out.append(keep ? c : '-');
        }
        String cleaned = out.toString();
        int start = 0;
        int end = cleaned.length();
        while (start < end && (cleaned.charAt(start) == '.' || cleaned.charAt(start) == ' ')) {
            start++;
        }
        while (end > start && (cleaned.charAt(end - 1) == '.' || cleaned.charAt(end - 1) == ' ')) {
            end--;
        }
        String trimmed = cleaned.substring(start, end);
        return trimmed.isEmpty() ? "unknown" : trimmed;
    }
}
