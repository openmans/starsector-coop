package coop.launcher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * The build identity of an installed mod folder: the git commit stamped into {@code jars/coop.jar}'s
 * manifest by the build.
 *
 * <p>Versions alone cannot answer "is the staged build newer". Two builds of {@code 0.6.0} are
 * different programs, and the launcher already discarded a legitimately newer staged build because
 * its version string matched the installed one ("The staged v0.6.0 is not newer than the installed
 * v0.6.0; it was discarded" while the banner said an update was available). The commit is what
 * actually changed, so it is what the swap decision compares.
 *
 * <p>A missing commit is reported as {@code ""} and never guessed: an unreadable build must not be
 * treated as "different", or every broken manifest would justify an install.
 */
public final class CoopBuildId {

    /** Manifest attribute written by the build; see the jar {@code META-INF/MANIFEST.MF}. */
    public static final String MANIFEST_KEY = "Coop-Git-Commit";

    private CoopBuildId() {
    }

    /** The commit in a manifest text, or {@code ""} when the text carries none. Pure. */
    public static String parse(String manifestText) {
        if (manifestText == null || manifestText.isEmpty()) {
            return "";
        }
        for (String line : manifestText.split("\r?\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            if (!line.substring(0, colon).trim().equalsIgnoreCase(MANIFEST_KEY)) {
                continue;
            }
            return line.substring(colon + 1).trim();
        }
        return "";
    }

    /** The commit stamped into a jar, or {@code ""} when the jar or the attribute is unreadable. */
    public static String ofJar(Path jar) {
        if (jar == null || !Files.isRegularFile(jar)) {
            return "";
        }
        try (JarFile file = new JarFile(jar.toFile())) {
            Manifest manifest = file.getManifest();
            if (manifest == null) {
                return "";
            }
            String value = manifest.getMainAttributes().getValue(MANIFEST_KEY);
            return value == null ? "" : value.trim();
        } catch (IOException | RuntimeException ex) {
            return "";
        }
    }

    /** The commit of an installed mod folder, read from {@code jars/coop.jar}. */
    public static String ofModFolder(Path modDir) {
        if (modDir == null) {
            return "";
        }
        return ofJar(modDir.resolve("jars").resolve("coop.jar"));
    }
}
