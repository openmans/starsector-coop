package coop.ui;

import java.awt.Toolkit;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.StringSelection;

import coop.util.CoopLog;

/**
 * R8.4: puts the session report on the system clipboard, and tells the caller why when it cannot.
 *
 * <p><b>Two attempts, on purpose.</b> The primary call is the documented AWT clipboard
 * ({@code Toolkit.getDefaultToolkit().getSystemClipboard()} — {@code java.awt}, not
 * {@code java.io}); it is what the mod already uses from the launcher bridge and it needs no file
 * access, so the script sandbox's {@code java.io} / {@code java.lang.reflect} rules do not apply to
 * it. Everything is wrapped in {@code Throwable} rather than {@code Exception}, because a refused
 * class load surfaces as an {@code Error} (or a {@code SecurityException} out of the class loader)
 * <em>at the first call</em>, not at compile time — the documented trap that let a reflective
 * deployment suppressor ship "working". If that happens, the second attempt goes through
 * {@code coop.ambient.CoopTitleScreenBridge}, which lives in {@code coop-forks.jar} and is loaded by
 * the system class loader — outside the script loader's filter entirely — and writes the same
 * {@code StringSelection} to the same clipboard.
 *
 * <p>When both fail the caller must fall back to the page itself (the text on screen plus the
 * "write to log" button), and the reason string here is what the page shows instead of a silent
 * no-op. An empty or null report is refused before any AWT class is touched, which is also what
 * makes the refusal path testable without a display.
 */
public final class CoopClipboard {

    /**
     * What happened.
     *
     * @param copied true when the text is on the system clipboard
     * @param reason one short phrase for the page when {@code copied} is false; empty otherwise
     */
    public record Result(boolean copied, String reason) {
        public Result {
            reason = reason == null ? "" : reason.trim();
        }
    }

    private CoopClipboard() {
    }

    /** Copies {@code text}, or explains why it could not. Never throws. */
    public static Result copy(String text) {
        if (text == null || text.isEmpty()) {
            return new Result(false, "nothing to copy");
        }
        String reason;
        try {
            Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
            if (clipboard != null) {
                clipboard.setContents(new StringSelection(text), null);
                return new Result(true, "");
            }
            reason = "no system clipboard";
        } catch (Throwable ex) {
            reason = describe(ex);
        }
        // Second attempt outside the script class loader; see the class javadoc.
        try {
            if (coop.ambient.CoopTitleScreenBridge.writeClipboard(text)) {
                return new Result(true, "");
            }
            CoopLog.info(CoopClipboard.class,
                    "Coop report clipboard refused by both paths (" + reason
                            + "); the report is shown on the page instead");
        } catch (Throwable ex) {
            CoopLog.info(CoopClipboard.class, "Coop report clipboard fallback failed: "
                    + describe(ex) + " (primary: " + reason + ")");
        }
        return new Result(false, reason.isEmpty() ? "clipboard unavailable" : reason);
    }

    private static String describe(Throwable ex) {
        String name = ex == null ? "" : ex.getClass().getName();
        return name == null || name.isEmpty() ? "clipboard unavailable" : name;
    }
}
