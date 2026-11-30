package coop.chat;

import coop.campaign.CoopDelimited;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * In-game co-op text chat service (Item 5).
 *
 * <p>Maintains a bounded ring buffer of the last {@value #MAX_HISTORY} messages, enforces a
 * {@value #MAX_TEXT_LENGTH}-character message limit, sanitizes control characters, and applies a
 * per-sender token/window rate limit ({@value #MAX_PER_WINDOW} messages per
 * {@value #RATE_WINDOW_MILLIS} ms) so chat can never flood the reliable TCP stream.
 *
 * <p><b>R9: a message may carry a spot.</b> A line that answers a ping - or one that <em>is</em> a
 * ping, posted into the window as a line - travels with the {@link CoopChatSpot} it is about, so the
 * receiving window can draw a clickable coordinate tail. The spot is optional and travels as four
 * trailing body fields that an older peer simply ignores (it reads field 3 as the text and never
 * looks further), so the wire stays backward compatible.
 */
public final class CoopChatService {

    public static final int MAX_HISTORY = 100;
    public static final int MAX_TEXT_LENGTH = 240;
    public static final int MAX_PER_WINDOW = 5;
    public static final long RATE_WINDOW_MILLIS = 3_000L;

    public record ChatMessage(String senderId, String senderName, String text, long sentAtMillis,
                              CoopChatSpot spot) {
        public ChatMessage {
            senderId = senderId == null ? "" : senderId.trim();
            senderName = senderName == null || senderName.isBlank() ? "Pilot" : senderName.trim();
            text = sanitize(text);
        }

        /** A message with no spot, which is most of them. */
        public ChatMessage(String senderId, String senderName, String text, long sentAtMillis) {
            this(senderId, senderName, text, sentAtMillis, null);
        }

        public boolean hasSpot() {
            return spot != null;
        }
    }


    private static volatile CoopChatService active;

    private final Deque<ChatMessage> history = new ArrayDeque<>();
    private final Map<String, Deque<Long>> senderWindows = new HashMap<>();

    public static void install(CoopChatService service) {
        active = service;
    }

    public static void uninstall() {
        active = null;
    }

    public static CoopChatService active() {
        return active;
    }

    /**
     * Records a chat message if non-blank and within the sender's rate limit. Returns the accepted
     * sanitized {@link ChatMessage}, or {@code null} if blank or rate-limited.
     */
    public synchronized ChatMessage accept(String senderId, String senderName,
                                           String rawText, long nowMillis) {
        return accept(senderId, senderName, rawText, nowMillis, null);
    }

    /** {@link #accept(String, String, String, long)} with the spot the line is about, or null. */
    public synchronized ChatMessage accept(String senderId, String senderName,
                                           String rawText, long nowMillis, CoopChatSpot spot) {
        String clean = sanitize(rawText);
        if (clean.isEmpty()) {
            return null;
        }
        String key = senderId == null ? "" : senderId.trim();
        Deque<Long> timestamps = senderWindows.computeIfAbsent(key, k -> new ArrayDeque<>());
        while (!timestamps.isEmpty() && nowMillis - timestamps.peekFirst() >= RATE_WINDOW_MILLIS) {
            timestamps.pollFirst();
        }
        if (timestamps.size() >= MAX_PER_WINDOW) {
            return null;
        }
        timestamps.addLast(nowMillis);

        return store(new ChatMessage(key, senderName, clean, nowMillis, spot));
    }

    /**
     * Stores a message without touching the sender's rate window.
     *
     * <p>For lines this side generates rather than receives: a {@code MAP_MARK} posted into the chat
     * window as a line with its coordinates. Those must never consume the partner's chat budget - a
     * player pinging six times in a second would otherwise be unable to type for the rest of the
     * window.
     */
    public synchronized ChatMessage record(ChatMessage message) {
        if (message == null || message.text().isEmpty()) {
            return null;
        }
        return store(message);
    }

    private ChatMessage store(ChatMessage msg) {
        history.addLast(msg);
        while (history.size() > MAX_HISTORY) {
            history.pollFirst();
        }
        return msg;
    }

    public synchronized List<ChatMessage> recent(int limit) {
        if (limit <= 0 || history.isEmpty()) {
            return List.of();
        }
        List<ChatMessage> all = new ArrayList<>(history);
        int from = Math.max(0, all.size() - limit);
        return List.copyOf(all.subList(from, all.size()));
    }

    public synchronized void clear() {
        history.clear();
        senderWindows.clear();
    }

    public static String sanitize(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_TEXT_LENGTH));
        for (int i = 0; i < raw.length() && sb.length() < MAX_TEXT_LENGTH; i++) {
            char c = raw.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t') {
                sb.append(' ');
            } else if (c >= 0x20 && c != 0x7F) {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    /**
     * The wire body. Four fields are the message itself; a spot appends four more, which an older
     * peer ignores because it never reads past the text. {@code CoopDelimited.field} escapes the
     * separator inside every field, so a pipe in a message cannot shift the layout.
     */
    public static String encode(ChatMessage msg) {
        String base = CoopDelimited.field(msg.senderId()) + "|"
                + CoopDelimited.field(msg.senderName()) + "|"
                + msg.sentAtMillis() + "|"
                + CoopDelimited.field(msg.text());
        CoopChatSpot spot = msg.spot();
        if (spot == null) {
            return base;
        }
        return base + "|" + CoopDelimited.field(spot.place())
                + "|" + spot.x() + "|" + spot.y()
                + "|" + CoopDelimited.field(spot.entityId());
    }

    public static ChatMessage decode(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        List<String> f = CoopDelimited.split(body);
        if (f.size() < 4) {
            return null;
        }
        long ts = 0L;
        try {
            ts = Long.parseLong(f.get(2).trim());
        } catch (NumberFormatException ignored) {
            // keep 0
        }
        ChatMessage msg = new ChatMessage(f.get(0), f.get(1), f.get(3), ts, decodeSpot(f));
        return msg.text().isEmpty() ? null : msg;
    }

    /** The trailing spot fields, or null when the body carries none (or carries a broken one). */
    private static CoopChatSpot decodeSpot(List<String> fields) {
        if (fields.size() < 8) {
            return null;
        }
        try {
            return new CoopChatSpot(fields.get(4), Float.parseFloat(fields.get(5).trim()),
                    Float.parseFloat(fields.get(6).trim()), fields.get(7));
        } catch (NumberFormatException ex) {
            // A spot with an unreadable number is a message without a spot, not a lost message.
            return null;
        }
    }
}
