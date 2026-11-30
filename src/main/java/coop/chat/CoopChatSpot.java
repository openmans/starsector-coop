package coop.chat;

/**
 * A point a chat line points at: the place it is in and the coordinates inside it.
 *
 * <p><b>Why the coordinates live on the line.</b> Two players talk about places — "there", next to a
 * derelict, on the far side of the system — and a chat line that says "go here" without saying
 * <em>where</em> is half a sentence. The window therefore draws every line that knows a spot with a
 * clickable tail, and the tail is the one serialisation this class owns:
 *
 * <pre>{@code [Al Gebbar 1250, -340]}</pre>
 *
 * <p>The place may be empty (a spot in hyperspace, or one this side cannot name), in which case the
 * tail is just {@code [1250, -340]}. The numbers are whole campaign units, rounded on the way out,
 * because a chat line is not a navigation solution and {@code -340.47182} is noise.
 *
 * <p><b>{@link #parseTail} is the inverse and is deliberately strict.</b> It only accepts a bracket
 * group at the very end of the line whose inside is {@code <place>|<empty> <x>, <y>} with {@code x}
 * and {@code y} as plain decimal numbers. Anything else is "this line has no tail" — a player who
 * types {@code [1, 2]} into chat gets a tail (that is the format), but a line ending in
 * {@code [see log]} or {@code [Done]} reads as prose, exactly like the player meant.
 *
 * <p>Engine-free and pure: no {@code Global}, no font, so the format is testable without a game.
 */
public record CoopChatSpot(String place, float x, float y, String entityId) {

    /** Longest place name drawn in a tail: a system name, not a sentence. */
    public static final int MAX_PLACE_CHARS = 40;

    /** No spot at all. Callers prefer {@code null} for "no spot"; this is for record defaults. */
    public static final CoopChatSpot NONE = new CoopChatSpot("", 0f, 0f, "");

    public CoopChatSpot {
        place = sanitizePlace(place);
        entityId = entityId == null ? "" : entityId.trim();
        if (!Float.isFinite(x)) {
            x = 0f;
        }
        if (!Float.isFinite(y)) {
            y = 0f;
        }
    }

    /** A spot with no entity behind it: clicking it copies the coordinates. */
    public static CoopChatSpot at(String place, float x, float y) {
        return new CoopChatSpot(place, x, y, "");
    }

    /** A spot that names an entity, so clicking it can lay in a course. */
    public static CoopChatSpot ofEntity(String place, float x, float y, String entityId) {
        return new CoopChatSpot(place, x, y, entityId);
    }

    public boolean hasPlace() {
        return !place.isEmpty();
    }

    /** True when a click can resolve a real entity and lay a course instead of copying. */
    public boolean hasEntity() {
        return !entityId.isEmpty();
    }

    /** {@code 1250, -340} — what the clipboard receives. */
    public String coordinatesText() {
        return Math.round(x) + ", " + Math.round(y);
    }

    /** {@code [Al Gebbar 1250, -340]} — what the chat line ends with, and what the click hit-tests. */
    public String tail() {
        return "[" + (place.isEmpty() ? "" : place + " ") + coordinatesText() + "]";
    }

    /**
     * The tail of {@code line}, or {@code null} when it does not end in one.
     *
     * <p>Parsed from the right: the last {@code ]} must be the last character, the last {@code [}
     * opens the group, and the group's last comma separates {@code y} from {@code <place> <x>}. That
     * order is what lets a place name contain spaces and the parse stay unambiguous.
     */
    public static CoopChatSpot parseTail(String line) {
        if (line == null) {
            return null;
        }
        String text = line.trim();
        int end = text.length() - 1;
        if (end < 3 || text.charAt(end) != ']') {
            return null;
        }
        int open = text.lastIndexOf('[');
        if (open < 0 || open >= end) {
            return null;
        }
        String inner = text.substring(open + 1, end).trim();
        int comma = inner.lastIndexOf(',');
        if (comma <= 0) {
            return null;
        }
        String yText = inner.substring(comma + 1).trim();
        String before = inner.substring(0, comma).trim();
        int space = before.lastIndexOf(' ');
        String xText = space < 0 ? before : before.substring(space + 1);
        String place = space < 0 ? "" : before.substring(0, space).trim();
        Float x = number(xText);
        Float y = number(yText);
        if (x == null || y == null) {
            return null;
        }
        return new CoopChatSpot(place, x, y, "");
    }

    /** {@code line} without its coordinate tail; the line itself when it has none. */
    public static String stripTail(String line) {
        if (line == null) {
            return "";
        }
        if (parseTail(line) == null) {
            return line;
        }
        String text = line.trim();
        int open = text.lastIndexOf('[');
        return open <= 0 ? "" : text.substring(0, open).trim();
    }

    /**
     * A plain decimal number, or {@code null}. Stricter than
     * {@code Double.parseDouble} on purpose: exponents, {@code NaN} and digit grouping with spaces
     * are not what a tail carries, and accepting them would make {@code [see 1 e5, 2]} a spot.
     */
    private static Float number(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        int i = raw.charAt(0) == '+' || raw.charAt(0) == '-' ? 1 : 0;
        int digits = 0;
        int dots = 0;
        for (; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= '0' && c <= '9') {
                digits++;
            } else if (c == '.') {
                dots++;
                if (dots > 1) {
                    return null;
                }
            } else {
                return null;
            }
        }
        if (digits == 0) {
            return null;
        }
        try {
            return Float.parseFloat(raw);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** Brackets and commas would make the tail unparseable; everything else is kept, cut short. */
    private static String sanitizePlace(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(raw.length(), MAX_PLACE_CHARS));
        boolean pendingSpace = false;
        for (int i = 0; i < raw.length() && out.length() < MAX_PLACE_CHARS; i++) {
            char c = raw.charAt(i);
            if (c == '[' || c == ']' || c == ',') {
                continue;
            }
            if (c == '\r' || c == '\n' || c == '\t') {
                pendingSpace = out.length() > 0;
                continue;
            }
            if (pendingSpace) {
                out.append(' ');
                pendingSpace = false;
            }
            out.append(c);
        }
        return out.toString().trim();
    }
}
