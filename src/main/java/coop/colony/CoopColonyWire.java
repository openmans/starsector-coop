package coop.colony;

import coop.campaign.CoopDelimited;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The governance half of R10: the short structured messages the two players exchange about a colony,
 * carried inside the existing {@code DIALOG_VOTE} control message.
 *
 * <p><b>Why {@code DIALOG_VOTE} and not a new message type.</b> The roadmap names the existing vote
 * mechanic as the thing to reuse, and the transport's message enum is an exhaustive switch with two
 * policy tables to argue a new type through (reliable-or-not, and the per-channel allow lists). What
 * this feature needs is exactly what a vote is: a small request, a small answer, both of which are
 * worthless once stale. {@code DIALOG_VOTE} is already the unreliable control channel for that shape
 * of traffic, and its body is free-form text, so a distinguishable prefix is enough to route on.
 *
 * <p><b>The prefix is the whole routing rule.</b> {@link CoopNetPump} checks
 * {@link #isGovernance(String)} before its dialog-vote decoder; a body that does not start with
 * {@code CGV1|} is somebody else's and is left untouched. A governor message is therefore
 * distinguishable even when the dialog spectator state has never seen a dialog.
 *
 * <p><b>Every field is escaped.</b> Colony, system and player ids can contain {@code |} in theory, and
 * the body travels through the transport's JSON string escaping once more on the way out. Reusing
 * {@link CoopDelimited#field(String)} keeps the two layers independent.
 */
public final class CoopColonyWire {

    /** The body prefix. Versioned because the kind list may grow. */
    public static final String PREFIX = "CGV1";

    private static final char SEPARATOR = '|';
    private static final int MAX_FIELDS = 12;
    /** Defensive cap on one body: a governance message is a handful of short ids. */
    public static final int MAX_BODY_CHARS = 1_200;

    /** What the message is about. */
    public enum Kind {
        /** Guest &rarr; governor: "may I edit this colony?" (R10.1 "попросить"). */
        REQUEST_EDIT,
        /** Governor &rarr; partner: allow or revoke direct edits on one colony. */
        GRANT_EDIT,
        /** Either &rarr; partner: the governor seat changes hands. */
        SET_GOVERNOR,
        /** A player is on the way to defend a colony (R10.5). */
        DEFENCE_CLAIM,
        /** A system is claimed by, or released from, a player (R10.7). */
        SYSTEM_CLAIM,
        /** R10.6: "may I do this destructive thing?" */
        VOTE_REQUEST,
        /** The answer to {@link #VOTE_REQUEST}. */
        VOTE_REPLY
    }

    private CoopColonyWire() {
    }

    /**
     * One decoded governance message.
     *
     * @param fields everything after the kind, in the order the sender wrote it
     */
    public record GovMessage(Kind kind, List<String> fields) {

        public GovMessage {
            kind = kind == null ? Kind.VOTE_REQUEST : kind;
            fields = fields == null ? List.of() : List.copyOf(fields);
        }

        /** The field at {@code index}, or {@code ""} when the sender omitted it. */
        public String field(int index) {
            return index >= 0 && index < fields.size() ? fields.get(index) : "";
        }

        public long longField(int index, long fallback) {
            String raw = field(index).trim();
            if (raw.isEmpty()) {
                return fallback;
            }
            try {
                return Long.parseLong(raw);
            } catch (NumberFormatException ex) {
                return fallback;
            }
        }

        public boolean booleanField(int index) {
            return Boolean.parseBoolean(field(index).trim());
        }
    }

    /** Encodes one message. A blank kind or too many fields is a programming error, so it throws. */
    public static String encode(Kind kind, String... fields) {
        if (kind == null) {
            throw new IllegalArgumentException("kind is null");
        }
        if (fields != null && fields.length > MAX_FIELDS) {
            throw new IllegalArgumentException("too many governance fields: " + fields.length);
        }
        StringBuilder body = new StringBuilder(PREFIX);
        body.append(SEPARATOR).append(kind.name());
        if (fields != null) {
            for (String field : fields) {
                body.append(SEPARATOR).append(CoopDelimited.field(field));
            }
        }
        String encoded = body.toString();
        if (encoded.length() > MAX_BODY_CHARS) {
            throw new IllegalArgumentException("governance body is too long: " + encoded.length());
        }
        return encoded;
    }

    /** True when this body belongs to this class; the pump's routing check. */
    public static boolean isGovernance(String body) {
        return body != null && body.startsWith(PREFIX + SEPARATOR);
    }

    /**
     * Decodes a governance body.
     *
     * @return the message, or {@code null} when the body is not ours, is truncated, or names an
     *         unknown kind — a malformed governance message must be dropped, never thrown into the
     *         net pump
     */
    public static GovMessage decode(String body) {
        if (!isGovernance(body) || body.length() > MAX_BODY_CHARS) {
            return null;
        }
        List<String> parts = CoopDelimited.split(body);
        if (parts.size() < 2) {
            return null;
        }
        Kind kind;
        try {
            kind = Kind.valueOf(parts.get(1).trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
        List<String> fields = new ArrayList<>(Math.max(0, parts.size() - 2));
        for (int i = 2; i < parts.size(); i++) {
            fields.add(parts.get(i));
        }
        return new GovMessage(kind, fields);
    }
}
