package coop.launcher;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The launcher used to decide "is this update newer" by version string alone, and discarded a
 * legitimately newer staged build whose version matched ("The staged v0.6.0 is not newer than the
 * installed v0.6.0"). The commit in the jar manifest is what actually changed, so it has to be read
 * correctly - and an unreadable manifest must never look like a different build.
 */
class CoopBuildIdTest {

    @Test
    void theCommitIsReadFromTheManifest() {
        String manifest = "Manifest-Version: 1.0\r\n"
                + "Implementation-Version: 0.6.6\r\n"
                + "Coop-Git-Commit: 27583976b71d\r\n"
                + "\r\n";
        assertEquals("27583976b71d", CoopBuildId.parse(manifest));
    }

    @Test
    void surroundingWhitespaceAndCaseDoNotMatter() {
        assertEquals("abc123", CoopBuildId.parse("coop-git-commit:   abc123  \n"));
        assertEquals("abc123", CoopBuildId.parse("  Coop-Git-Commit :abc123\n\n"));
    }

    @Test
    void aManifestWithoutTheAttributeIsNotABuild() {
        assertEquals("", CoopBuildId.parse("Manifest-Version: 1.0\nImplementation-Version: 0.6.6\n"));
        assertEquals("", CoopBuildId.parse(""));
        assertEquals("", CoopBuildId.parse(null));
    }

    @Test
    void aContinuationLineIsNotMistakenForTheAttribute() {
        String manifest = "Manifest-Version: 1.0\n"
                + "Coop-Git-Commit-Extra: nope\n"
                + "Coop-Git-Commit: real\n";
        assertEquals("real", CoopBuildId.parse(manifest));
    }

    @Test
    void aMissingJarOrFolderIsAnEmptyBuild() {
        assertEquals("", CoopBuildId.ofJar(null));
        assertEquals("", CoopBuildId.ofModFolder(null));
        assertEquals("", CoopBuildId.ofJar(java.nio.file.Path.of("does", "not", "exist.jar")));
    }
}
