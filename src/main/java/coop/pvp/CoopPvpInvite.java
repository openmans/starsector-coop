package coop.pvp;

import coop.campaign.CoopDelimited;

import java.util.List;

/**
 * R5: the invitation that stands between a host's idea of a duel and a guest being yanked into one.
 *
 * <p>A PvP arena starts a real battle on the host's machine and a puppet arena on the guest's, so the
 * guest is asked first. This class is the offer, the reply and their wire form; {@link CoopPvpInviteLedger}
 * is the host-side state machine that decides whether an answered offer may still start anything.
 *
 * <p>The body travels in one {@code PVP_INVITE} message, so the accept/decline path needs no new
 * vocabulary: {@code PVP1|O|...} is an offer, {@code PVP1|A|...} an accept, {@code PVP1|D|...} a
 * decline and {@code PVP1|C|...} a cancel. Every free-text field goes through
 * {@link CoopDelimited#field}, so a hull name containing {@code |} cannot split the frame.
 */
public record CoopPvpInvite(String inviteId, String hostPlayerId, String guestPlayerId,
                            String hostShipVariantId, String guestShipVariantId,
                            String hostShipName, String guestShipName, long createdAtMillis) {

    /** Wire version marker: a body from a future build is ignored rather than misread. */
    public static final String WIRE_VERSION = "PVP1";
    /** How long an unanswered offer stands. Long enough to read, short enough that a stale one dies. */
    public static final long DEFAULT_TTL_MILLIS = 60_000L;

    /** What a {@code PVP_INVITE} body is. */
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

    /** One reply to an offer: which invite, whether it was accepted, and why. */
    public record Reply(String inviteId, Kind kind, String reason) {

        public Reply {
            inviteId = inviteId == null ? "" : inviteId.trim();
            reason = reason == null ? "" : reason.trim();
        }

        public boolean accepted() {
            return kind == Kind.ACCEPT;
        }
    }

    public CoopPvpInvite {
        inviteId = trim(inviteId);
        hostPlayerId = trim(hostPlayerId);
        guestPlayerId = trim(guestPlayerId);
        hostShipVariantId = trim(hostShipVariantId);
        guestShipVariantId = trim(guestShipVariantId);
        hostShipName = trim(hostShipName);
        guestShipName = trim(guestShipName);
    }

    /**
     * A fresh invite id. Deterministic from the session and a host-side counter: no random source, no
     * clock - two offers from the same host in one session are told apart by the counter alone, which
     * is exactly what the reply has to correlate with.
     */
    public static String newInviteId(String sessionId, long seq) {
        String session = trim(sessionId);
        if (session.isEmpty()) {
            session = "session";
        }
        return session + "-pvp-" + Math.max(0L, seq);
    }

    /** The setup this invite proposes, once both players are known. */
    public CoopPvpSetup toSetup() {
        return CoopPvpSetup.create(inviteId, hostPlayerId, guestPlayerId,
                hostShipVariantId, guestShipVariantId);
    }

    /** True when the offer names two players and two hulls, i.e. it could start an arena. */
    public boolean isValid() {
        return !inviteId.isEmpty() && !hostPlayerId.isEmpty() && !guestPlayerId.isEmpty()
                && !hostPlayerId.equals(guestPlayerId);
    }

    // ---- wire -----------------------------------------------------------------------------------

    /** The offer body: {@code PVP1|O|inviteId|host|guest|hostVariant|guestVariant|hostName|guestName|createdAt}. */
    public static String encodeOffer(CoopPvpInvite invite) {
        if (invite == null) {
            return "";
        }
        return WIRE_VERSION + '|' + Kind.OFFER.code() + '|'
                + CoopDelimited.field(invite.inviteId()) + '|'
                + CoopDelimited.field(invite.hostPlayerId()) + '|'
                + CoopDelimited.field(invite.guestPlayerId()) + '|'
                + CoopDelimited.field(invite.hostShipVariantId()) + '|'
                + CoopDelimited.field(invite.guestShipVariantId()) + '|'
                + CoopDelimited.field(invite.hostShipName()) + '|'
                + CoopDelimited.field(invite.guestShipName()) + '|'
                + invite.createdAtMillis();
    }

    /** The reply body: {@code PVP1|A|inviteId|reason}. */
    public static String encodeReply(Reply reply) {
        if (reply == null || reply.inviteId().isEmpty()) {
            return "";
        }
        return WIRE_VERSION + '|' + reply.kind().code() + '|'
                + CoopDelimited.field(reply.inviteId()) + '|'
                + CoopDelimited.field(reply.reason());
    }

    /** Parses an offer body, or null when it is not a valid offer of this version. */
    public static CoopPvpInvite decodeOffer(String body) {
        List<String> f = fields(body);
        if (f == null || Kind.of(code(f, 1)) != Kind.OFFER || f.size() < 10) {
            return null;
        }
        CoopPvpInvite invite = new CoopPvpInvite(f.get(2), f.get(3), f.get(4), f.get(5), f.get(6),
                f.get(7), f.get(8), parseLong(f.get(9), 0L));
        return invite.isValid() ? invite : null;
    }

    /** Parses a reply body, or null when it is not a reply of this version. */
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
