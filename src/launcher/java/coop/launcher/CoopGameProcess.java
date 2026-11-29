package coop.launcher;

import java.io.File;
import java.io.IOException;
import java.util.Objects;

/**
 * Starts {@code starsector.exe} the way a double-click would: the install root as working directory,
 * no inherited streams, output discarded.
 *
 * <p>The launcher deliberately does not own the game's lifetime. Closing the launcher window never
 * kills the game, and the window stays open after Launch only to keep tailing the log.
 *
 * <p><b>R2c: the one password handoff.</b> The lobby password is never written to
 * {@code saves/common/coop_options.json.data}; it travels in this process's environment, which the
 * game inherits. {@code starsector.exe} reads its own {@code vmparams} and ignores its command line,
 * so an environment variable is the only channel that does not put the secret on disk - see
 * {@code coop.net.CoopNetStartupConfig.LAUNCH_PASSWORD_ENV} for the reader and the reasoning.
 */
public final class CoopGameProcess {

    private CoopGameProcess() {
    }

    /**
     * Starts the game with no password handoff - the plain "play" path.
     *
     * @param layout the install to start
     * @return the started process, whose only use is its pid and exit code
     * @throws IOException when the executable is missing or the OS refuses to start it
     */
    public static Process launch(CoopInstallLayout layout) throws IOException {
        return launch(layout, "");
    }

    /**
     * The same start, carrying this launch's lobby password in the child's environment.
     *
     * @param layout   the install to start
     * @param password the session password typed in the launcher; blank means no handoff
     * @return the started process, whose only use is its pid and exit code
     * @throws IOException when the executable is missing or the OS refuses to start it
     */
    public static Process launch(CoopInstallLayout layout, String password) throws IOException {
        Objects.requireNonNull(layout, "layout");
        File exe = layout.starsectorExe();
        if (!exe.isFile()) {
            throw new IOException("starsector.exe not found at " + exe);
        }
        ProcessBuilder builder = new ProcessBuilder(exe.getAbsolutePath());
        builder.directory(layout.installRoot());
        // The game writes its own log; anything it puts on stdout would otherwise fill a pipe nobody
        // reads and eventually block it.
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        String secret = password == null ? "" : password;
        if (secret.isEmpty()) {
            // The launcher may have been started from a shell that already carries this variable;
            // clearing it means "no password this launch" rather than inheriting somebody's secret.
            builder.environment().remove(coop.net.CoopNetStartupConfig.LAUNCH_PASSWORD_ENV);
        } else {
            builder.environment().put(coop.net.CoopNetStartupConfig.LAUNCH_PASSWORD_ENV, secret);
        }
        return builder.start();
    }
}
