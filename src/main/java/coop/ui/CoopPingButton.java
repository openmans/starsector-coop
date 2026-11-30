package coop.ui;

import com.fs.starfarer.api.util.Misc;

import java.awt.Color;

/**
 * R8.4: the {@code ПИНГ} / {@code PING} button in the bottom-right corner of the campaign map, and
 * the rectangle it occupies — which is also what the click path and the guest's input blocker test.
 *
 * <p><b>Geometry.</b> The button's right edge sits {@link #RIGHT_MARGIN} px from the right screen
 * edge and its bottom edge {@link #BOTTOM_MARGIN} px above the bottom edge. That clears the vanilla
 * campaign bar (which is a little under 40 px tall and does not put a clickable control in this
 * corner) and stays inside the map, so the button is reachable at any zoom level. The size follows
 * the bitmap font's line height, so it never clips the label at any resolution.
 *
 * <p><b>Look.</b> Inactive: the HUD's own dark panel shade under a hairline in
 * {@code Misc.getHighlightColor()} — the same vocabulary as the ally economy panel, so it reads as
 * part of the HUD rather than as a vanilla control. Armed: the fill lightens and the border and text
 * go to the highlight colour at full strength, which is the mode's only visual state: a player who
 * cannot tell whether the mode is on will ping the map while trying to order a fleet and lose the
 * order.
 *
 * <p>Everything engine-side is guarded: this draws inside the render pass, and one throw here costs
 * the button, never the frame.
 */
public final class CoopPingButton {

    /** Gap from the right screen edge to the button's right edge, in UI-coordinate pixels. */
    static final float RIGHT_MARGIN = 8f;
    /** Gap from the bottom screen edge to the button's bottom edge, in UI-coordinate pixels. */
    /**
     * {@code 20}, not {@code 40}: the HUD status rows start at {@code y = 60} measured from the bottom
     * edge, so a button whose top edge reached {@code 63} overlapped the first line whenever
     * {@code coop.hudCorner} put the rows on the right. The button takes the strip below them.
     */
    static final float BOTTOM_MARGIN = 20f;
    /** Horizontal padding inside the button. */
    static final float PAD_X = 10f;
    /** Vertical padding inside the button. */
    static final float PAD_Y = 4f;

    static final Color TEXT_COLOR = new Color(200, 200, 200);
    /** The same dark navy the HUD's economy panel uses. */
    static final Color FILL_COLOR = new Color(8, 12, 18);
    /** Only reached when {@code Misc} cannot be read; see {@link CoopColors}. */
    static final Color HIGHLIGHT_FALLBACK = new Color(120, 190, 255);

    /** The rectangle as last drawn; null whenever the button is hidden or the HUD is off. */
    private static volatile CoopLinkHud.PillRect activeRect;

    private CoopPingButton() {
    }

    /** {@code ПИНГ} in the player's language, {@code PING} otherwise. */
    public static String label() {
        return CoopUiLang.tr("PING", "ПИНГ");
    }

    /**
     * The button's box in UI coordinates (origin bottom-left, y up) for a given label width and font
     * line height. Pure, so the margins are unit-testable without GL.
     */
    static CoopLinkHud.PillRect rectFor(float screenWidth, float textWidth, float lineHeight) {
        float w = textWidth + PAD_X * 2f;
        float h = lineHeight + PAD_Y * 2f;
        return new CoopLinkHud.PillRect(screenWidth - RIGHT_MARGIN - w, BOTTOM_MARGIN, w, h);
    }

    /** The rect the last render pass drew, or null; the click path and the blocker test against it. */
    public static CoopLinkHud.PillRect activeRect() {
        return activeRect;
    }

    public static boolean isPointInButton(float x, float y) {
        CoopLinkHud.PillRect rect = activeRect;
        return rect != null && rect.contains(x, y);
    }

    /** Forgets the rect before a frame that does not draw the button, so stale clicks are not ours. */
    static void clear() {
        activeRect = null;
    }

    /** Test hook, mirroring {@code CoopLinkHud.setActiveRejoinPillForTest}: pins the click rect. */
    public static void setActiveRectForTest(CoopLinkHud.PillRect rect) {
        activeRect = rect;
    }

    /**
     * Draws the button for this frame and records its rect. Called from
     * {@link CoopLinkHud#render()} after the rejoin pill and before the HUD rows, so the button is
     * present whether or not any row is.
     */
    static void draw(CoopBitmapFont font, float screenWidth, float lineHeight) {
        if (font == null) {
            clear();
            return;
        }
        String text = label();
        CoopLinkHud.PillRect rect = rectFor(screenWidth, font.width(text), lineHeight);
        activeRect = rect;
        boolean on = CoopPingMode.isActive();
        boolean hovered = CoopLinkHud.isMouseInside(rect);
        Color accent = highlightColor();
        float ar = accent.getRed() / 255f;
        float ag = accent.getGreen() / 255f;
        float ab = accent.getBlue() / 255f;
        if (on) {
            // Armed: the highlight is the fill, not just the frame - the mode must be unmistakable.
            CoopTitleScreenOverlay.drawRect(rect.x(), rect.y(), rect.w(), rect.h(), ar, ag, ab, 0.30f);
        } else {
            CoopTitleScreenOverlay.drawRect(rect.x(), rect.y(), rect.w(), rect.h(),
                    FILL_COLOR.getRed() / 255f, FILL_COLOR.getGreen() / 255f,
                    FILL_COLOR.getBlue() / 255f, 0.86f);
        }
        float borderAlpha = on ? 0.95f : (hovered ? 0.80f : 0.35f);
        CoopTitleScreenOverlay.drawBorder(rect.x(), rect.y(), rect.w(), rect.h(), ar, ag, ab, borderAlpha);
        Color textColor = on ? Color.WHITE : (hovered ? accent : TEXT_COLOR);
        font.draw(text, rect.x() + PAD_X, rect.y() + rect.h() - PAD_Y, textColor);
    }

    /** {@code Misc.getHighlightColor()} behind the same guard every other engine colour uses. */
    private static Color highlightColor() {
        if (!CoopColors.settingsPresent()) {
            return HIGHLIGHT_FALLBACK;
        }
        try {
            Color color = Misc.getHighlightColor();
            return color == null ? HIGHLIGHT_FALLBACK : color;
        } catch (RuntimeException | LinkageError ex) {
            return HIGHLIGHT_FALLBACK;
        }
    }
}
