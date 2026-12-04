package coop.sandbox;

import coop.campaign.CoopDelimited;

import java.util.List;

/**
 * R11: the invitation that stands between a host's idea of a sandbox and a guest being pulled into
 * one.
 *
 * <p>Like the PvP duel this is an offer the guest must answer; unlike it, the offer does not name a
 * hull each pilot flies - the sandbox is where hulls get created, so the invitation only names the
 * arena and its two players. The host's starting variant travels for diagnostics and for the
 * synthetic first fleet, not as a choice the guest made.
 *
 * <p>The body travels in one {@code SANDBOX_INVITE} message: {@code SBX1|O|...} is an offer,
 * {@code SBX1|A|...} an accept, {@code SBX1|D|...} a decline and {@code SBX1|C|...} a cancel. Free
 * text goes through {@link CoopDelimited#field}, so a player name containing {@code |} cannot split
 * the frame.
 */
public record CoopSandboxInvite(String inviteId, String hostPlayerId, String guestPlayerId,
                                String hostShipVariantId, String hostName, String guestName,
                                long createdAtMillis) {

    /** Wire version marker: a body from a future build is ignored rather than misread. */
    public static final String WIRE_VERSION = "SBX1";
    /** How long an unanswered offer stands. */
    public static final long DEFAULT_TTL_MILLIS = 60_000L;

    /** What a {@code SANDBOX_INVITE} body is. */
    public enum Kind {
        OFFER('O'),
        ACCEPT('A'),
        DECLINE('D'),
        CANCEL('C');

        private final char code;

        Kind(char code) {
            this.code = code;
        }

        public char code() {
            return code;
        }

        /** The kind a wire code names, or null for an unknown one. */
        public static Kind of(char code) {
            for (Kind kind : values()) {
                if (kind.code == code) {
                    return kind;
                }
            }
            return null;
        }
    }

    /** One reply to an offer. */
    public record Reply(String inviteId, Kind kind, String reason) {

        public Reply {
            inviteId = inviteId == null ? "" : inviteId.trim();
            reason = reason == null ? "" : reason.trim();
        }

        public boolean accepted() {
            return kind == Kind.ACCEPT;
        }
    }

    public CoopSandboxInvite {
        inviteId = trim(inviteId);
        hostPlayerId = trim(hostPlayerId);
        guestPlayerId = trim(guestPlayerId);
        hostShipVariantId = trim(hostShipVariantId);
        hostName = trim(hostName);
        guestName = trim(guestName);
    }

    /**
     * A fresh invite id, deterministic from the session and a host-side counter: no random source
     * and no clock, so two offers in one session are told apart by the counter alone.
     */
    public static String newInviteId(String sessionId, long seq) {
        String session = trim(sessionId);
        if (session.isEmpty()) {
            session = "session";
        }
        return session + "-sandbox-" + Math.max(0L, seq);
    }

    /** The arena this invite proposes. */
    public CoopSandboxSetup toSetup() {
        return CoopSandboxSetup.create(inviteId, hostPlayerId, guestPlayerId, hostShipVariantId);
    }

    public boolean isValid() {
        return !inviteId.isEmpty() && !hostPlayerId.isEmpty() && !guestPlayerId.isEmpty()
                && !hostPlayerId.equals(guestPlayerId);
    }

    // ---- wire -----------------------------------------------------------------------------------

    public static String encodeOffer(CoopSandboxInvite invite) {
        if (invite == null) {
            return "";
        }
        return WIRE_VERSION + '|' + Kind.OFFER.code() + '|'
                + CoopDelimited.field(invite.inviteId()) + '|'
                + CoopDelimited.field(invite.hostPlayerId()) + '|'
                + CoopDelimited.field(invite.guestPlayerId()) + '|'
                + CoopDelimited.field(invite.hostShipVariantId()) + '|'
                + CoopDelimited.field(invite.hostName()) + '|'
                + CoopDelimited.field(invite.guestName()) + '|'
                + invite.createdAtMillis();
    }

    public static String encodeReply(Reply reply) {
        if (reply == null || reply.inviteId().isEmpty()) {
            return "";
        }
        return WIRE_VERSION + '|' + reply.kind().code() + '|'
                + CoopDelimited.field(reply.inviteId()) + '|'
                + CoopDelimited.field(reply.reason());
    }

    public static CoopSandboxInvite decodeOffer(String body) {
        List<String> f = fields(body);
        if (f == null || Kind.of(code(f, 1)) != Kind.OFFER || f.size() < 9) {
            return null;
        }
        CoopSandboxInvite invite = new CoopSandboxInvite(f.get(2), f.get(3), f.get(4), f.get(5),
                f.get(6), f.get(7), parseLong(f.get(8), 0L));
        return invite.isValid() ? invite : null;
    }

    public static Reply decodeReply(String body) {
        List<String> f = fields(body);
        if (f == null || f.size() < 3) {
            return null;
        }
        Kind kind = Kind.of(code(f, 1));
        if (kind == null || kind == Kind.OFFER) {
            return null;
        }
        String inviteId = f.get(2).trim();
        if (inviteId.isEmpty()) {
            return null;
        }
        return new Reply(inviteId, kind, f.size() > 3 ? f.get(3) : "");
    }

    private static List<String> fields(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        List<String> fields = CoopDelimited.split(body);
        if (fields.size() < 2 || !WIRE_VERSION.equals(fields.get(0).trim())) {
            return null;
        }
        return fields;
    }

    private static char code(List<String> fields, int index) {
        String raw = index < fields.size() ? fields.get(index).trim() : "";
        return raw.isEmpty() ? ' ' : raw.charAt(0);
    }

    private static long parseLong(String raw, long fallback) {
        try {
            return Long.parseLong(raw == null ? "" : raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
