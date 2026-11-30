package coop.chat;

/**
 * One line of the chat window, as it is drawn and clicked.
 *
 * <p>A line is {@code [Pilot] text} and, when it knows a spot, a coordinate tail:
 *
 * <pre>{@code [Arthur] go here [Al Gebbar 1250, -340]}</pre>
 *
 * <p>The tail is the {@link CoopChatSpot}'s own {@code toString} shape, which is also what
 * {@link CoopChatSpot#parseTail} reads back, so what is drawn and what is clicked can never disagree
 * about where the spot is. Sender and text are the chat service's sanitised values; this class adds
 * nothing but the layout of the two.
 */
public record CoopChatLine(String senderName, String text, CoopChatSpot spot) {

    public CoopChatLine {
        senderName = senderName == null || senderName.isBlank() ? "Pilot" : senderName.trim();
        text = text == null ? "" : text.trim();
    }

    /** The line for a stored message, tail included when the message carried a spot. */
    public static CoopChatLine of(CoopChatService.ChatMessage message) {
        if (message == null) {
            return new CoopChatLine("Pilot", "", null);
        }
        return new CoopChatLine(message.senderName(), message.text(), message.spot());
    }

    public boolean hasSpot() {
        return spot != null;
    }

    /** {@code [Pilot] text}, without the tail: what the layout measures before placing the tail. */
    public String head() {
        return "[" + senderName + "] " + text;
    }

    /** The whole drawn line: head, one space, the tail when there is one. */
    public String format() {
        return hasSpot() ? head() + " " + spot.tail() : head();
    }
}
