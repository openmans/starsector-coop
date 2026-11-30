package coop.ui;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * R8.4: the text behind Intel &rarr; Coop Session &rarr; «Скопировать отчёт».
 *
 * <p><b>Why a report and not a log upload.</b> Support questions here start with "which build, which
 * mods, which code" — three facts a player would otherwise retype by hand from three different
 * screens, and the fourth is the last minute of their own log. One button that produces all four in
 * one block, formatted for a chat message, is what turns "it does not work" into a diagnosis.
 *
 * <p><b>Pure by construction.</b> Every source is passed in as data: the build identity and the mod
 * list from {@code CoopHandshakeManifest.capture()}, the session reading from the pump and the log
 * tail from {@link coop.util.CoopLog}. Nothing here touches the engine, the clipboard or the file
 * system, so the whole format is unit-testable — including the two rules that matter most:
 *
 * <ul>
 *   <li><b>the tail is cut, never whole.</b> A report is something a player pastes; the last
 *       {@link #LOG_TAIL_LINES} lines are the part anyone reads.</li>
 *   <li><b>no secrets leave the machine.</b> A log line that mentions a password, a token or an API
 *       key has the value replaced with {@code <redacted>} before it can reach the clipboard — a
 *       player pasting a report into a public thread must not be shipping the session password.</li>
 * </ul>
 *
 * <p>The block is bracketed by {@link #BEGIN} / {@link #END} so the same text, written into
 * {@code starsector.log} by the page's fallback button, is greppable in one range.
 */
public final class CoopReport {

    /** How many of the most recent captured log lines a report carries. */
    public static final int LOG_TAIL_LINES = 80;

    /** How many distinct {@code COOP-*} codes a report lists, newest last. */
    public static final int MAX_CODES = 24;

    /** Written into the log ahead of the text by the fallback button, and included in the text. */
    public static final String BEGIN = "COOP-REPORT-BEGIN";

    /** Written into the log after the text by the fallback button, and included in the text. */
    public static final String END = "COOP-REPORT-END";

    /**
     * One enabled mod, as the handshake manifest knows it: id, display name and version. The path is
     * deliberately not carried — it is an absolute path with the player's account name in it, and no
     * diagnosis has ever needed it.
     */
    public record ModLine(String id, String name, String version) {
        public ModLine {
            id = id == null ? "" : id.trim();
            name = name == null ? "" : name.trim();
            version = version == null ? "" : version.trim();
        }

        /** {@code coop 0.2.52}, or just the id when a mod declares no version. */
        public String text() {
            if (id.isEmpty() && name.isEmpty()) {
                return version.isEmpty() ? "(unnamed mod)" : version;
            }
            String label = id.isEmpty() ? name : id;
            return version.isEmpty() ? label : label + " " + version;
        }
    }

    /** What the session looks like right now: role, state, partner, party size, the shared pause. */
    public record Session(String role, String state, String partner, int peers, boolean paused,
                          String pauseText) {
        public Session {
            role = role == null || role.isBlank() ? "NONE" : role.trim();
            state = state == null ? "" : state.trim();
            partner = partner == null ? "" : partner.trim();
            pauseText = pauseText == null ? "" : pauseText.trim();
        }
    }

    /** Everything a report is built from. Any list may be null; {@link #build} treats that as empty. */
    public record Data(String modVersion, String gitCommit, String gameVersion, List<ModLine> mods,
                       Session session, List<String> recentLog) {
        public Data {
            modVersion = modVersion == null ? "" : modVersion.trim();
            gitCommit = gitCommit == null ? "" : gitCommit.trim();
            gameVersion = gameVersion == null ? "" : gameVersion.trim();
            mods = mods == null ? List.of() : List.copyOf(mods);
            session = session == null ? new Session("NONE", "", "", 0, false, "") : session;
            recentLog = recentLog == null ? List.of() : List.copyOf(recentLog);
        }
    }

    /**
     * A JSON-shaped credential pair: {@code "password":"hunter2"}. Kept separate from the assignment
     * form because the value there is quoted and may contain spaces, and a single pattern that tries
     * to be both ends up matching the key of the next pair as its value.
     */
    private static final Pattern JSON_SECRET = Pattern.compile(
            "(?i)(\"(?:coop[._-])?(?:password|passwd|passphrase|secret|token"
                    + "|launch[_-]?password|api[_-]?key|auth[_-]?key|access[_-]?key|key)\"\\s*:\\s*\")([^\"]*)(\")");

    /**
     * An assignment-shaped credential: {@code coop.password=hunter2}, {@code api_key: ABC123}. The key
     * name must start a word, so {@code monkey=1} is not treated as a {@code key}.
     */
    private static final Pattern ASSIGNED_SECRET = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])(\"?(?:coop[._-])?(?:password|passwd|passphrase|secret|token"
                    + "|launch[_-]?password|api[_-]?key|auth[_-]?key|access[_-]?key|key)\"?\\s*[=:]\\s*)"
                    + "(\"?)([^\"\\s,;}]+)");

    /** A support code the doctor writes: {@code COOP-MODS}, {@code COOP-DESYNC}, {@code COOP-SEED}. */
    private static final Pattern COOP_CODE = Pattern.compile("COOP-[A-Z][A-Z0-9]*(?:-[A-Z0-9]+)*");

    private CoopReport() {
    }

    /**
     * The whole report. Never null, never throws: a section whose source is missing says so instead
     * of disappearing, because a report with a silently missing section reads as "there were no mods".
     */
    public static String build(Data data) {
        Data value = data == null ? new Data("", "", "", List.of(), null, List.of()) : data;
        List<String> lines = new ArrayList<>(160);
        lines.add(BEGIN);
        lines.add("coop report");
        lines.add("mod: " + orUnknown("coop", value.modVersion())
                + (value.gitCommit().isEmpty() ? "" : " (git " + value.gitCommit() + ")"));
        lines.add("game: " + orUnknown("", value.gameVersion()));
        Session session = value.session();
        lines.add("session: role=" + session.role()
                + " state=" + (session.state().isEmpty() ? "unknown" : session.state())
                + " partner=" + (session.partner().isEmpty() ? "none" : session.partner())
                + " peers=" + session.peers()
                + " paused=" + session.paused());
        if (session.paused() || !session.pauseText().isEmpty()) {
            lines.add("pause: " + (session.pauseText().isEmpty() ? "shared pause is held"
                    : scrub(session.pauseText())));
        }

        lines.add("== mods (" + value.mods().size() + ") ==");
        if (value.mods().isEmpty()) {
            lines.add("  (the mod list could not be read)");
        } else {
            for (ModLine mod : value.mods()) {
                lines.add("  " + mod.text());
            }
        }

        List<String> tail = tail(value.recentLog(), LOG_TAIL_LINES);
        List<String> codes = extractCodes(tail);
        lines.add("== COOP codes (" + codes.size() + ") ==");
        if (codes.isEmpty()) {
            lines.add("  (none in the last " + tail.size() + " lines)");
        } else {
            for (String code : codes) {
                lines.add("  " + code);
            }
        }

        lines.add("== co-op log (last " + tail.size() + " of " + value.recentLog().size()
                + " lines) ==");
        if (tail.isEmpty()) {
            lines.add("  (no coop log lines captured yet)");
        } else {
            for (String line : tail) {
                lines.add("  " + scrub(line));
            }
        }
        lines.add(END);
        return String.join("\n", lines);
    }

    /**
     * The last {@code max} entries, oldest first. A list at or under the cap is returned unchanged,
     * which is what keeps a short session's report byte-for-byte the log it quotes.
     */
    public static List<String> tail(List<String> lines, int max) {
        if (lines == null || lines.isEmpty() || max < 1) {
            return List.of();
        }
        if (lines.size() <= max) {
            List<String> copy = new ArrayList<>(lines.size());
            for (String line : lines) {
                copy.add(line == null ? "" : line);
            }
            return copy;
        }
        List<String> copy = new ArrayList<>(max);
        for (int i = lines.size() - max; i < lines.size(); i++) {
            copy.add(lines.get(i) == null ? "" : lines.get(i));
        }
        return copy;
    }

    /**
     * The distinct {@code COOP-*} codes in the given lines, in the order they first appear and capped
     * at {@link #MAX_CODES}. Codes are what the doctor and the handshake put in the log so a support
     * reader can jump straight to the failure class; duplicates say nothing and are folded.
     */
    public static List<String> extractCodes(List<String> lines) {
        if (lines == null || lines.isEmpty()) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String line : lines) {
            if (line == null || line.isEmpty()) {
                continue;
            }
            Matcher matcher = COOP_CODE.matcher(line);
            while (matcher.find() && seen.size() < MAX_CODES) {
                seen.add(matcher.group());
            }
            if (seen.size() >= MAX_CODES) {
                break;
            }
        }
        return List.copyOf(seen);
    }

    /**
     * Replaces the value of anything that reads like a credential in {@code line}: the key name and
     * the separator survive, the value becomes {@code <redacted>}. Two passes — the quoted JSON form
     * first, so its value's own quotes do not leave a tail behind. Never returns null.
     */
    public static String scrub(String line) {
        if (line == null || line.isEmpty()) {
            return "";
        }
        String quoted = JSON_SECRET.matcher(line).replaceAll("$1<redacted>$3");
        return ASSIGNED_SECRET.matcher(quoted).replaceAll("$1$2<redacted>");
    }

    /** How many lines {@link #build} produced, for the page's "copied: N lines" notice. */
    public static int lineCount(String report) {
        if (report == null || report.isEmpty()) {
            return 0;
        }
        int lines = 1;
        for (int i = 0; i < report.length(); i++) {
            if (report.charAt(i) == '\n') {
                lines++;
            }
        }
        return lines;
    }

    /** The report split for a line-per-paragraph tooltip; an empty report has no lines. */
    public static List<String> lines(String report) {
        if (report == null || report.isEmpty()) {
            return List.of();
        }
        return List.of(report.split("\n", -1));
    }

    private static String orUnknown(String label, String value) {
        if (value != null && !value.isEmpty()) {
            // A locale-independent literal: the report is read by support, not by the game's formatter.
            return label.isEmpty() ? value : label + " " + value;
        }
        return label.isEmpty() ? "unknown" : label + " unknown";
    }
}
