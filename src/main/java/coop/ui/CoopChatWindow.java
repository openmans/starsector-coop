package coop.ui;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import coop.chat.CoopChatLine;
import coop.chat.CoopChatService;
import coop.chat.CoopChatSpot;
import coop.util.CoopLog;
import org.lwjgl.input.Keyboard;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.ToDoubleFunction;

/**
 * R9: the co-op chat as a <b>window in the HUD</b> instead of a modal dialog.
 *
 * <p><b>Why a window.</b> The old chat was an interaction dialog: opening it stopped the
 * campaign map, took the mouse, and had to be dismissed before the player could do anything else. A
 * chat is a background channel - the world must keep running and the ship must keep answering the
 * helm while someone types. So the window is drawn by {@link CoopLinkHud} in the same
 * {@code aboveUIBelowTooltips} pass as the rest of the HUD: an opaque panel of the engine's panel
 * colour under a hairline in the engine's highlight colour, the same vocabulary as the ally economy
 * box and the PING button.
 *
 * <p><b>Collapsed and expanded.</b> Collapsed the window is <b>not drawn at all</b> — no title bar,
 * no unread count, no fill: the player asked for the chat to be invisible until it is wanted, and a
 * permanent strip of panel in the corner of the map is not a HUD, it is clutter. Expanded is the
 * title, the last {@value #VISIBLE_LINES} lines and an input row. F8 flips between them -
 * {@code coop.chatKey}, still installed by {@code CoopTimeLock} through
 * {@link coop.input.CoopChatInputListener}. The key is the whole entry point, which is why it keeps
 * working while nothing is drawn. The window is <em>not</em> modal: the campaign keeps ticking and
 * the mouse still drives the fleet.
 *
 * <p><b>Typing, without a dialog.</b> There is no {@code TextFieldAPI} outside a dialog, so the input
 * row is a string this class owns and the characters come from {@code InputEventAPI.getEventChar()}
 * - the same Unicode character the engine's own text fields receive, which is what makes Russian
 * typing work: a Cyrillic key arrives as {@code 'ф'}, not as a virtual-key code. Backspace, Enter,
 * Esc and Up/Down are handled by key code. While the window is open every keyboard event is
 * <b>consumed</b>, so the helm does not answer the keys typed into it; while it is closed nothing but
 * the chat key is touched.
 *
 * <p><b>Clickable coordinates.</b> A line that knows a spot draws its tail
 * ({@link CoopChatSpot#tail()}); a click on that tail either lays in a course for the entity (when the
 * spot names one) or copies the coordinates and says so in the feed. Camera movement is not attempted:
 * the campaign API has no "look here" call, and a mod that guessed at one would fight the player's
 * own scroll.
 *
 * <p><b>State is static</b>, like {@code CoopPingMode}: the input listener, the HUD that draws the
 * window and the pump that feeds it are three different objects installed independently, and the
 * window is one per player, not one per object. Everything engine-side is wrapped - this runs in the
 * render pass, where one throw costs the frame.
 */
public final class CoopChatWindow {

    /** Fixed width of the panel, in UI-coordinate pixels. */
    public static final float WIDTH = 380f;

    /** Fixed height of the expanded panel, in UI-coordinate pixels. */
    public static final float HEIGHT = 150f;

    /** Gap from the left screen edge to the panel, the same margin the HUD rows use. */
    public static final float MARGIN_X = CoopLinkHud.SIDE_MARGIN;

    /**
     * Gap from the bottom screen edge to the panel. Above the vanilla campaign bar (a little under
     * 40 px) and clear of the PING button, which now sits 220 px up on the right-hand side, so the
     * two never overlap and neither is a click trap for the other.
     */
    public static final float MARGIN_BOTTOM = 52f;

    /** How many chat lines the expanded window shows. */
    public static final int VISIBLE_LINES = 8;

    /** How many sent lines the Up/Down history keeps. */
    public static final int MAX_SENT_HISTORY = 20;

    /** Same ceiling the service applies to a message; the field cannot outgrow the wire. */
    public static final int MAX_INPUT_CHARS = CoopChatService.MAX_TEXT_LENGTH;

    /** Padding inside the panel, and above the panel when the HUD rows have to clear it. */
    static final float PAD = 5f;
    static final float ROW_GAP = 6f;
    /** Height of the collapsed title bar, floored so it is legible with a tiny font. */
    static final float TITLE_BAR_MIN_HEIGHT = 18f;

    /** Input row marker. ASCII on purpose: the bitmap font has no chevron glyph. */
    static final String INPUT_PROMPT = "> ";
    /** What a line with more text than the panel is cut with; the font has the period. */
    static final String ELLIPSIS = "..";
    /** Cursor drawn at the end of the input row while the window holds the keyboard. */
    static final String CURSOR = "_";

    static final Color FILL_COLOR = new Color(8, 12, 18);
    static final Color TEXT_COLOR = new Color(200, 200, 200);
    static final Color OWN_TEXT_COLOR = new Color(225, 225, 225);
    /** The coordinate tail: the one part of a line that is a click target, so it reads as one. */
    static final Color SPOT_COLOR = new Color(150, 200, 255);
    static final Color INPUT_COLOR = new Color(235, 235, 235);
    /** Only reached when {@code Misc} cannot be read; see {@link CoopColors}. */
    static final Color HIGHLIGHT_FALLBACK = new Color(120, 190, 255);

    /** One laid-out line: the drawn text and, when it has one, the clickable tail box. */
    public record LineBox(String head, CoopChatSpot spot, CoopLinkHud.PillRect tailRect, float topY) {
        public boolean hasTail() {
            return spot != null && tailRect != null;
        }
    }

    /** What a click on a tail did. */
    public enum SpotAction {
        /** Nothing: no spot, or neither the course nor the clipboard accepted it. */
        NONE,
        /** A course was laid in for the spot's entity. */
        COURSE,
        /** The coordinates went to the clipboard and the feed said so. */
        COPIED
    }

    /**
     * The engine half of a tail click, injected so the click path is testable without a game. The
     * live implementation is {@code CoopLinkHud}'s: campaign UI for the course, {@code CoopClipboard}
     * for the copy, {@code CoopFeed} for the line.
     */
    public interface SpotTarget {
        boolean layInCourse(String entityId);

        boolean copy(String text);

        void feed(String line);
    }

    // ---- state (static: one window per player, see the class javadoc) --------------------------

    private static volatile boolean open;
    private static volatile int unread;
    private static final StringBuilder input = new StringBuilder();
    private static final List<String> sentHistory = new ArrayList<>();
    private static int historyCursor = -1;
    private static String historyDraft = "";

    private static volatile Consumer<String> sender = text -> {
    };
    private static volatile CoopChatService service;

    /** The panel as last drawn; null when nothing is drawn (no session, or a dialog owns the screen). */
    private static volatile CoopLinkHud.PillRect activeRect;
    /** The lines as last drawn, for the tail hit test. */
    private static volatile List<LineBox> activeLines = List.of();

    /** How long the formatted transcript is reused before it is rebuilt from the service. */
    static final long LINES_CACHE_MILLIS = 100L;
    private static volatile List<CoopChatLine> cachedLines;
    private static volatile long cachedLinesAtMillis;

    private CoopChatWindow() {
    }

    /**
     * Wires the window to the session's chat service and to the pump's sender. Called once per pump;
     * idempotent.
     */
    public static void install(CoopChatService chatService, Consumer<String> send) {
        service = chatService;
        sender = send == null ? text -> {
        } : send;
    }

    /** The service the window reads, or null when no session has been wired yet. */
    public static CoopChatService service() {
        return service;
    }

    /** Clears every piece of state. For tests, and for a session teardown that must not leak a draft. */
    public static void resetForTests() {
        open = false;
        unread = 0;
        input.setLength(0);
        sentHistory.clear();
        historyCursor = -1;
        historyDraft = "";
        sender = text -> {
        };
        service = null;
        activeRect = null;
        activeLines = List.of();
        cachedLines = null;
        cachedLinesAtMillis = 0L;
    }

    // ---- open / close --------------------------------------------------------------------------

    public static boolean isOpen() {
        return open;
    }

    public static void setOpen(boolean wantOpen) {
        if (wantOpen) {
            open();
        } else {
            close();
        }
    }

    /** Expands the window and marks everything read. Idempotent. */
    public static void open() {
        open = true;
        unread = 0;
        activeLines = List.of();
    }

    /**
     * Collapses the window — which also makes it disappear: the collapsed window draws nothing at
     * all, so the rect and the line boxes of the last frame are dropped here rather than left to be
     * hit-tested for one more frame.
     *
     * <p>Deliberately keeps the draft: a player who presses F8 to look at the map mid-sentence must
     * get their sentence back, and the unread counter is kept as state so a future indicator can use
     * it.
     */
    public static void close() {
        open = false;
        historyCursor = -1;
        activeLines = List.of();
        activeRect = null;
    }

    public static void toggle() {
        setOpen(!open);
    }

    /** True while something is drawn, i.e. the window can be clicked. */
    public static boolean isVisible() {
        return activeRect != null;
    }

    /**
     * True when the window owns the keyboard: open, and no vanilla dialog or menu is over it. A
     * dialog keeps its own keys - the window is non-modal, not keyboard-greedy.
     */
    public static boolean ownsKeyboard() {
        if (!open) {
            return false;
        }
        try {
            SectorAPI sector = Global.getSector();
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            return ui == null || (!ui.isShowingDialog() && !ui.isShowingMenu());
        } catch (Throwable ex) {
            // No engine (unit tests, teardown): the window is all there is, so it has the keys.
            return true;
        }
    }

    // ---- unread --------------------------------------------------------------------------------

    /** One more line arrived. Counted only while the window is collapsed. */
    public static void noteMessage() {
        if (!open) {
            unread = Math.min(999, unread + 1);
        }
    }

    public static int unread() {
        return unread;
    }

    public static void clearUnread() {
        unread = 0;
    }

    /**
     * {@code ЧАТ} — the window's title while it is open. The window has no collapsed form any more,
     * so the unread count is state ({@link #unread()}) rather than a suffix nobody would see.
     */
    public static String title() {
        return CoopUiLang.tr("CHAT", "ЧАТ");
    }

    // ---- the input row -------------------------------------------------------------------------

    public static String inputText() {
        return input.toString();
    }

    /** Replaces the input row. Cut to {@link #MAX_INPUT_CHARS}; escape characters are dropped. */
    public static void setInput(String text) {
        input.setLength(0);
        if (text == null) {
            return;
        }
        for (int i = 0; i < text.length() && input.length() < MAX_INPUT_CHARS; i++) {
            char c = text.charAt(i);
            if (c >= 0x20 && c != 0x7F) {
                input.append(c);
            }
        }
    }

    /** Appends one typed character. Control characters and the field ceiling are ignored. */
    public static void appendChar(char typed) {
        if (typed < 0x20 || typed == 0x7F || input.length() >= MAX_INPUT_CHARS) {
            return;
        }
        input.append(typed);
    }

    public static void backspace() {
        if (input.length() > 0) {
            input.setLength(input.length() - 1);
        }
    }

    /**
     * Enter: sends the input row and clears it.
     *
     * <p>A blank row is not an error - it is a player who changed their mind - and it does not go
     * into the Up/Down history either, because a history full of empty strings is a history that
     * eats the first Up press.
     *
     * @return the text that was sent, or {@code ""} when there was nothing to send
     */
    public static String submit() {
        String text = input.toString().trim();
        input.setLength(0);
        historyCursor = -1;
        historyDraft = "";
        if (text.isEmpty()) {
            return "";
        }
        sentHistory.add(text);
        while (sentHistory.size() > MAX_SENT_HISTORY) {
            sentHistory.remove(0);
        }
        try {
            sender.accept(text);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopChatWindow.class, "Coop chat window could not send the typed message", ex);
        }
        return text;
    }

    public static int sentHistorySize() {
        return sentHistory.size();
    }

    /** Up: walk back through what was sent, keeping the unsent draft for the way down. */
    public static void historyUp() {
        if (sentHistory.isEmpty()) {
            return;
        }
        if (historyCursor < 0) {
            historyDraft = input.toString();
            historyCursor = sentHistory.size();
        }
        if (historyCursor > 0) {
            historyCursor--;
        }
        setInput(sentHistory.get(historyCursor));
    }

    /** Down: walk forward, and back to the draft past the newest entry. */
    public static void historyDown() {
        if (historyCursor < 0) {
            return;
        }
        if (historyCursor < sentHistory.size() - 1) {
            historyCursor++;
            setInput(sentHistory.get(historyCursor));
            return;
        }
        historyCursor = -1;
        setInput(historyDraft);
    }

    /**
     * One key-down while the window owns the keyboard.
     *
     * <p>Every key is consumed - that is the point of the window: the helm must not answer the keys
     * that are being typed. {@code typed} is the engine's Unicode character for the key, already
     * layout-mapped, which is what makes Cyrillic work; {@code modifierDown} suppresses text entry so
     * Ctrl+V does not type a {@code v} into the row.
     *
     * @return true when the window was open and swallowed the key
     */
    public static boolean handleKeyDown(int keyCode, char typed, boolean modifierDown) {
        if (!ownsKeyboard()) {
            return false;
        }
        switch (keyCode) {
            case Keyboard.KEY_ESCAPE -> {
                close();
                return true;
            }
            case Keyboard.KEY_RETURN, Keyboard.KEY_NUMPADENTER -> {
                submit();
                return true;
            }
            case Keyboard.KEY_BACK -> {
                backspace();
                return true;
            }
            case Keyboard.KEY_UP -> {
                historyUp();
                return true;
            }
            case Keyboard.KEY_DOWN -> {
                historyDown();
                return true;
            }
            default -> {
                if (!modifierDown) {
                    appendChar(typed);
                }
                return true;
            }
        }
    }

    // ---- geometry ------------------------------------------------------------------------------

    /**
     * The panel's box in UI coordinates (origin bottom-left, y up): bottom-left corner, fixed width,
     * and either the expanded height or the collapsed title bar.
     *
     * <p>Pure, so the player's two placement rules - "left bottom corner" and "above the vanilla
     * panels" - are asserted without GL.
     */
    public static CoopLinkHud.PillRect rect(float screenWidth, float screenHeight,
                                            float lineHeight, boolean expanded) {
        float h = expanded ? HEIGHT : Math.max(TITLE_BAR_MIN_HEIGHT, lineHeight + PAD * 2f);
        float w = WIDTH;
        float maxWidth = Math.max(80f, screenWidth - MARGIN_X * 2f);
        if (w > maxWidth) {
            w = maxWidth;
        }
        float y = MARGIN_BOTTOM;
        float top = y + h;
        if (top > screenHeight - 10f) {
            // A short screen (or a huge UI scale): slide down rather than off the top edge.
            y = Math.max(0f, screenHeight - 10f - h);
        }
        return new CoopLinkHud.PillRect(MARGIN_X, y, w, h);
    }

    /** The expanded panel as last drawn, or null when nothing is drawn. */
    public static CoopLinkHud.PillRect activeRect() {
        return activeRect;
    }

    /** Points the hit test at nothing, before a frame that does not draw the window. */
    public static void clearActive() {
        activeRect = null;
        activeLines = List.of();
    }

    /** True when a UI-coordinate point lands on the drawn panel. */
    public static boolean isPointInside(float uiX, float uiY) {
        CoopLinkHud.PillRect rect = activeRect;
        return rect != null && rect.contains(uiX, uiY);
    }

    /** The spot whose tail is under the point, or null. */
    public static CoopChatSpot tailAt(float uiX, float uiY) {
        for (LineBox box : activeLines) {
            if (box.hasTail() && box.tailRect().contains(uiX, uiY)) {
                return box.spot();
            }
        }
        return null;
    }

    /**
     * How far the HUD's own rows must move up so a bottom-anchored HUD does not land inside the
     * window.
     *
     * <p>Zero for a top corner (the rows grow downward from the top edge and never meet a bottom
     * panel) and zero when the widest row cannot reach the panel horizontally. Otherwise enough to
     * put the rows' first line above the panel's top edge plus {@link #ROW_GAP}.
     */
    public static float hudRowLift(CoopHudCorner corner, CoopLinkHud.PillRect window,
                                   float screenWidth, float rowWidth, float lineHeight) {
        if (window == null) {
            return 0f;
        }
        CoopHudCorner effective = corner == null ? CoopHudCorner.DEFAULT : corner;
        boolean top = effective == CoopHudCorner.TOP_LEFT || effective == CoopHudCorner.TOP_RIGHT;
        if (top) {
            return 0f;
        }
        boolean left = effective == CoopHudCorner.TOP_LEFT || effective == CoopHudCorner.BOTTOM_LEFT;
        float width = Math.max(0f, rowWidth);
        float rowX = left ? CoopLinkHud.SIDE_MARGIN : screenWidth - CoopLinkHud.SIDE_MARGIN - width;
        float rowRight = rowX + width;
        boolean overlap = rowRight > window.x() && rowX < window.x() + window.w();
        if (!overlap) {
            return 0f;
        }
        float wantTop = window.y() + window.h() + ROW_GAP;
        float haveTop = CoopLinkHud.BOTTOM_OFFSET + lineHeight;
        return Math.max(0f, wantTop - haveTop);
    }

    // ---- lines and their tails -----------------------------------------------------------------

    /**
     * The last {@code maxLines} lines of {@code history}, laid out top-down from {@code firstTopY}.
     *
     * <p>Pure: the glyph widths arrive as a function, so the tail's box - the one thing the click
     * path depends on - is asserted without a font or GL.
     *
     * @param maxWidth widest line that fits inside the panel, padding already subtracted
     */
    public static List<LineBox> layoutLines(List<CoopChatLine> lines, float panelX, float firstTopY,
                                            float lineHeight, int maxLines, float padX, float maxWidth,
                                            ToDoubleFunction<String> widthOf) {
        List<LineBox> boxes = new ArrayList<>();
        if (lines == null || lines.isEmpty() || maxLines <= 0 || widthOf == null) {
            return boxes;
        }
        int from = Math.max(0, lines.size() - maxLines);
        for (int i = from; i < lines.size(); i++) {
            CoopChatLine line = lines.get(i);
            String head = line.hasSpot() ? line.head() + " " : line.head();
            String tail = line.hasSpot() ? line.spot().tail() : "";
            float tailWidth = tail.isEmpty() ? 0f : (float) widthOf.applyAsDouble(tail);
            float headBudget = Math.max(24f, maxWidth - tailWidth);
            String fitted = fit(head, headBudget, widthOf);
            float headWidth = (float) widthOf.applyAsDouble(fitted);
            float topY = firstTopY - boxes.size() * lineHeight;
            CoopLinkHud.PillRect tailRect = tail.isEmpty()
                    ? null
                    : new CoopLinkHud.PillRect(panelX + padX + headWidth, topY - lineHeight,
                    tailWidth, lineHeight);
            boxes.add(new LineBox(fitted, line.spot(), tailRect, topY));
        }
        return boxes;
    }

    /** {@code text} cut to {@code maxWidth} with {@link #ELLIPSIS}; the whole text when it fits. */
    static String fit(String text, float maxWidth, ToDoubleFunction<String> widthOf) {
        if (text == null || text.isEmpty() || widthOf == null) {
            return text == null ? "" : text;
        }
        if (widthOf.applyAsDouble(text) <= maxWidth) {
            return text;
        }
        int end = text.length();
        while (end > 0) {
            String candidate = text.substring(0, end).stripTrailing() + ELLIPSIS;
            if (widthOf.applyAsDouble(candidate) <= maxWidth) {
                return candidate;
            }
            end--;
        }
        return ELLIPSIS;
    }

    // ---- clicking a tail -----------------------------------------------------------------------

    /** The feed line a successful copy posts. Exactly this, per the player's request. */
    public static String copiedLine() {
        return CoopUiLang.tr("Coordinates copied", "Координаты скопированы");
    }

    /** The feed line a successful course posts. */
    public static String courseLine() {
        return CoopUiLang.tr("Course laid in", "Курс проложен");
    }

    /**
     * A click landed on {@code spot}'s tail: lay a course when the spot names a live entity, else
     * copy the coordinates. The camera is deliberately not touched - the campaign API has no call
     * for it, and faking one would fight the player's own scroll.
     */
    public static SpotAction activateSpot(CoopChatSpot spot, SpotTarget target) {
        if (spot == null || target == null) {
            return SpotAction.NONE;
        }
        if (spot.hasEntity()) {
            boolean laid = false;
            try {
                laid = target.layInCourse(spot.entityId());
            } catch (RuntimeException | LinkageError ignored) {
                laid = false;
            }
            if (laid) {
                target.feed(courseLine());
                return SpotAction.COURSE;
            }
        }
        boolean copied = false;
        try {
            copied = target.copy(spot.coordinatesText());
        } catch (RuntimeException | LinkageError ignored) {
            copied = false;
        }
        if (copied) {
            target.feed(copiedLine());
            return SpotAction.COPIED;
        }
        return SpotAction.NONE;
    }

    /**
     * The engine half of a course: resolve the entity in the sector and hand it to the campaign UI's
     * own course layer. Guarded and total - a stale entity id from a partner's system is normal, and
     * it must cost the click, not the frame.
     */
    public static boolean layCourse(CampaignUIAPI ui, SectorAPI sector, String entityId) {
        if (ui == null || sector == null || entityId == null || entityId.isBlank()) {
            return false;
        }
        try {
            SectorEntityToken entity = sector.getEntityById(entityId.trim());
            if (entity == null) {
                return false;
            }
            ui.layInCourseForNextStep(entity);
            return true;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    // ---- drawing -------------------------------------------------------------------------------

    /**
     * True when this frame draws the window at all: only the expanded window is drawn. Collapsed, the
     * window is <b>invisible</b> by the player's request — no title, no unread counter, no fill — and
     * F8 is the only thing that brings it back. Pure, so the rule is asserted by a test instead of
     * being a claim about GL calls.
     */
    static boolean drawsInFrame(boolean expanded, boolean hasService, boolean chatInstalled) {
        return expanded && hasService && chatInstalled;
    }

    /**
     * Draws the window for this frame and records its rect and line boxes. Called from
     * {@link CoopLinkHud#render()} after the PING button, so nothing of the HUD is drawn over it.
     *
     * <p>A collapsed window returns before a single rectangle is issued: the player asked for the
     * chat to be invisible until it is wanted, and the chat key — not a title bar — is what opens it.
     */
    static void draw(CoopBitmapFont font, float screenWidth, float screenHeight, float lineHeight) {
        if (font == null || !drawsInFrame(open, service != null, chatInstalled())) {
            clearActive();
            return;
        }
        CoopLinkHud.PillRect rect = rect(screenWidth, screenHeight, lineHeight, true);
        activeRect = rect;
        Color accent = highlightColor();
        float ar = accent.getRed() / 255f;
        float ag = accent.getGreen() / 255f;
        float ab = accent.getBlue() / 255f;
        CoopTitleScreenOverlay.drawRect(rect.x(), rect.y(), rect.w(), rect.h(),
                FILL_COLOR.getRed() / 255f, FILL_COLOR.getGreen() / 255f,
                FILL_COLOR.getBlue() / 255f, 0.90f);
        CoopTitleScreenOverlay.drawBorder(rect.x(), rect.y(), rect.w(), rect.h(), ar, ag, ab, 0.70f);

        String title = CoopUiLang.tr("CHAT", "ЧАТ");
        font.draw(title, rect.x() + PAD, rect.y() + rect.h() - PAD, accent);

        // Input row sits on the panel's bottom edge; the lines fill what is between title and input.
        float inputTop = rect.y() + PAD + lineHeight;
        String typed = INPUT_PROMPT + input + CURSOR;
        // Longer than the panel: drop characters off the front, like every text field does, so the
        // caret is always the thing at the right edge.
        float inputBudget = rect.w() - PAD * 2f;
        while (typed.length() > 4 && font.width(typed) > inputBudget) {
            typed = typed.substring(1);
        }
        font.draw(typed, rect.x() + PAD, inputTop,
                ownsKeyboard() ? INPUT_COLOR : INPUT_COLOR.darker());
        String hint = CoopUiLang.tr("F8 close  Enter send", "F8 закрыть  Enter отправить");
        float hintWidth = font.width(hint);
        if (hintWidth + PAD * 4f < rect.w()) {
            font.draw(hint, rect.x() + rect.w() - PAD - hintWidth, inputTop, TEXT_COLOR.darker());
        }

        float firstLineTop = rect.y() + rect.h() - PAD - lineHeight - PAD;
        float available = firstLineTop - (inputTop + lineHeight + PAD);
        int room = lineHeight > 0f ? (int) Math.floor(available / lineHeight) : 0;
        int maxLines = Math.max(0, Math.min(VISIBLE_LINES, room));
        List<CoopChatLine> lines = recentLines();
        List<LineBox> boxes = layoutLines(lines, rect.x(), firstLineTop, lineHeight, maxLines,
                PAD, rect.w() - PAD * 2f, font::width);
        activeLines = boxes;
        for (LineBox box : boxes) {
            font.draw(box.head(), rect.x() + PAD, box.topY(), TEXT_COLOR);
            if (box.hasTail()) {
                font.draw(box.spot().tail(), box.tailRect().x(), box.topY(), SPOT_COLOR);
            }
        }
    }

    /**
     * True when a session installed the chat key - i.e. when there is somebody to chat with. The
     * window is a session feature, not a solo decoration: a lone player gets no panel in their
     * corner, exactly as they get no PING button.
     */
    private static boolean chatInstalled() {
        try {
            return coop.input.CoopChatInputListener.passThroughKeyCode() != coop.mark.CoopMarkKey.KEY_NONE;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * The last {@value #VISIBLE_LINES} lines, rebuilt at most every {@value #LINES_CACHE_MILLIS}.
     *
     * <p>The window is drawn at the frame rate, and the chat changes at the speed of typing: asking
     * the service for its ring buffer and re-wrapping eight lines sixty times a second would be work
     * done for nobody. The cache is short enough that a message appears on the next frame or two.
     */
    private static List<CoopChatLine> recentLines() {
        long now = System.currentTimeMillis();
        List<CoopChatLine> cached = cachedLines;
        CoopChatService svc = service;
        if (cached != null && now - cachedLinesAtMillis < LINES_CACHE_MILLIS) {
            return cached;
        }
        List<CoopChatLine> lines = new ArrayList<>();
        if (svc != null) {
            for (CoopChatService.ChatMessage message : svc.recent(VISIBLE_LINES)) {
                lines.add(CoopChatLine.of(message));
            }
        }
        List<CoopChatLine> built = List.copyOf(lines);
        cachedLines = built;
        cachedLinesAtMillis = now;
        return built;
    }

    /** {@code Misc.getHighlightColor()} behind the same guard every other engine colour uses. */
    private static Color highlightColor() {
        if (!CoopColors.settingsPresent()) {
            return HIGHLIGHT_FALLBACK;
        }
        try {
            Color color = com.fs.starfarer.api.util.Misc.getHighlightColor();
            return color == null ? HIGHLIGHT_FALLBACK : color;
        } catch (RuntimeException | LinkageError ex) {
            return HIGHLIGHT_FALLBACK;
        }
    }
}
