package coop.desync;

import coop.net.CoopConnectionRole;
import coop.ui.CoopDoctorMarker;

/**
 * R4-2: the three pieces of text a divergence produces - one feed line for the player, one WARN for
 * the log, and one {@code [COOP-DOCTOR]} marker a support helper can search for.
 *
 * <p><b>Report, never repair.</b> Nothing in the mod can merge two divergent campaign states, and a
 * detector that tried would destroy whichever half the player had not saved. The wording therefore
 * says what happened and where to look; it never promises a fix.
 *
 * <p><b>Why the component is named.</b> "Worlds diverged" alone sends the reader to a 4 MB log with
 * no idea what to search for. Naming the first differing component (clock, colonies, reputation, NPC
 * population) is the difference between a support thread that starts at the cause and one that
 * starts at "are you sure you both have the same mods".
 *
 * <p>Pure formatting: no logging, no engine, no state. The pump decides when to emit; this class
 * only makes sure both languages say the same thing and the marker stays one line.
 */
public final class CoopWorldFingerprintReport {

    /** Characters of a hash shown in the feed line; the full pair is on the marker. */
    static final int FEED_HASH_CHARS = 12;

    /** The greppable code on the marker line. */
    public static final String CODE = "COOP-DESYNC";

    private CoopWorldFingerprintReport() {
    }

    /**
     * The campaign-feed line. Russian is the mod's second UI language and the phrase "миры разошлись"
     * is the one the player-facing half is specified with; English says the same thing.
     *
     * <p>R8.8: the line now points at the repair control instead of stopping at "nothing was
     * repaired". The detector itself still repairs nothing - the host re-sends on an explicit press
     * - but a player who reads the line has to know there is a press to make, or the feature is a
     * warning with no next step.
     */
    public static String feedLine(boolean russian, String component, String localHash, String remoteHash) {
        String local = abbreviate(localHash);
        String remote = abbreviate(remoteHash);
        if (russian) {
            return "Кооп: миры разошлись - " + labelRu(component)
                    + " (" + local + " != " + remote + "). Это предупреждение: каноническое"
                    + " состояние можно переслать в Coop Session.";
        }
        return "Co-op: worlds diverged - " + labelEn(component)
                + " (" + local + " != " + remote + "). Warning only: Coop Session can re-send"
                + " the canonical state.";
    }

    /**
     * The WARN line. It carries both full hashes because that is the pair the two machines' logs are
     * lined up on, plus the component so the rest of the search is already narrowed.
     */
    public static String warnLine(String component, String localHash, String remoteHash) {
        return "Coop world fingerprint mismatch component=" + orNone(component)
                + " localHash=" + orNone(localHash)
                + " remoteHash=" + orNone(remoteHash)
                + " (report only; the campaign state was not touched)";
    }

    /**
     * The {@code [COOP-DOCTOR]} line. Deliberately one line with no newlines anywhere: the game has
     * no clipboard, so a helper can only tell the player "search for this string and paste the line",
     * and a multi-line dump would be selected by hand at the worst possible place.
     */
    public static String markerLine(String sessionId, CoopConnectionRole role,
                                    String localName, String remoteName,
                                    String component, String localHash, String remoteHash) {
        StringBuilder line = new StringBuilder(320);
        line.append(CoopDoctorMarker.PREFIX);
        append(line, "code", CODE);
        append(line, "sessionId", orNone(sessionId));
        append(line, "role", role == null ? CoopConnectionRole.NONE.name() : role.name());
        append(line, "source", "WORLD_FINGERPRINT");
        appendQuoted(line, "local", orNone(localName));
        appendQuoted(line, "remote", orNone(remoteName));
        append(line, "component", orNone(component));
        append(line, "localHash", orNone(localHash));
        append(line, "remoteHash", orNone(remoteHash));
        return line.toString();
    }

    /** Human label for the component name used on the wire and in the monitor. */
    public static String label(boolean russian, String component) {
        return russian ? labelRu(component) : labelEn(component);
    }

    static String labelEn(String component) {
        if (CoopWorldFingerprint.COMPONENT_DAY.equals(component)) {
            return "campaign clock";
        }
        if (CoopWorldFingerprint.COMPONENT_COLONIES.equals(component)) {
            return "colonies";
        }
        if (CoopWorldFingerprint.COMPONENT_REPUTATION.equals(component)) {
            return "reputation";
        }
        if (CoopWorldFingerprint.COMPONENT_NPC.equals(component)) {
            return "NPC fleets";
        }
        return orNone(component);
    }

    static String labelRu(String component) {
        if (CoopWorldFingerprint.COMPONENT_DAY.equals(component)) {
            return "время кампании";
        }
        if (CoopWorldFingerprint.COMPONENT_COLONIES.equals(component)) {
            return "колонии";
        }
        if (CoopWorldFingerprint.COMPONENT_REPUTATION.equals(component)) {
            return "репутация";
        }
        if (CoopWorldFingerprint.COMPONENT_NPC.equals(component)) {
            return "NPC-флоты";
        }
        return orNone(component);
    }

    static String abbreviate(String hash) {
        String value = hash == null ? "" : hash;
        if (value.isEmpty()) {
            return "<none>";
        }
        return value.length() <= FEED_HASH_CHARS ? value : value.substring(0, FEED_HASH_CHARS);
    }

    private static String orNone(String value) {
        return value == null || value.trim().isEmpty() ? "<none>" : value.trim();
    }

    private static void append(StringBuilder line, String key, String value) {
        line.append(' ').append(key).append('=').append(escape(value));
    }

    private static void appendQuoted(StringBuilder line, String key, String value) {
        line.append(' ').append(key).append("=\"").append(escape(value)).append('"');
    }

    /**
     * Escapes everything that could break the single-line contract. Backslash first for the same
     * reason {@link CoopDoctorMarker} does it first: the escapes added afterwards must not be escaped
     * again.
     */
    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (Character.isISOControl(c)) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }
}
