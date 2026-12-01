package coop.ui;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;

/**
 * The one place that knows how this engine reports pointer coordinates, and how to get them into the
 * UI space the co-op HUD is drawn in.
 *
 * <p><b>What the engine actually does.</b> {@code SettingsAPI.getScreenWidth()} is the <em>UI</em>
 * width, not the pixel width: {@code StarfarerSettings} sets it to {@code pixelWidth /
 * screenScaleMult} at startup ({@code CombatMain}: {@code uiWidth = (float) pixelWidth /
 * screenScaleMult}), and {@code getScreenWidthPixels()} is the call that returns pixels.
 * {@code SettingsAPI.getMouseX()} and {@code InputEventAPI.getX()} are both built with
 * {@code A.Ò00000(raw) = raw * uiWidth / pixelWidth}, i.e. they are <b>already</b> in the same units
 * as the rectangles the HUD draws. Dividing them by {@code getScreenScaleMult()} a second time — what
 * the HUD used to do — moves the pointer by a factor of the scale squared: at a UI scale of 2 a click
 * on a button near the bottom-right corner is looked up at a quarter of its distance from the
 * origin, misses the button, and falls through to vanilla as a move order. That is the PING button's
 * "the click does nothing" bug.
 *
 * <p><b>Why the fallback exists.</b> A reading is also tried divided by the scale, but only when the
 * reading cannot be a UI coordinate — it lies outside the UI screen, which no UI coordinate can do.
 * On this engine that branch never fires; on a build that reports window pixels it is what keeps the
 * button clickable. Stating both conventions explicitly is cheaper, and safer, than guessing which
 * one a given Starsector build uses.
 *
 * <p>Everything here is pure except {@link #surface()}, the single guarded engine read.
 */
public final class CoopUiScale {

    private CoopUiScale() {
    }

    /**
     * The screen the HUD is laid out on: the UI size plus the multiplier that produced it.
     *
     * <p>{@code width}/{@code height} are UI units — the space the drawn rectangles use.
     * {@code scale} is {@code getScreenScaleMult()}, i.e. {@code pixelWidth / uiWidth}; it is only
     * needed for the pixel-reading fallback described above.
     */
    public record Surface(float width, float height, float scale) {

        /** A surface with the scale forced into a sane range; never throws on bad input. */
        public static Surface of(float width, float height, float scale) {
            float safeScale = scale > 0f && scale < Float.POSITIVE_INFINITY ? scale : 1f;
            return new Surface(Math.max(0f, width), Math.max(0f, height), safeScale);
        }

        /**
         * True when a reading cannot be a UI coordinate. A UI coordinate is bounded by the UI screen,
         * so anything past its right or top edge is a pixel reading from a build that did not divide
         * by the scale. This gate is what stops the fallback from ever accepting a point that a
         * UI-space engine reports just outside a HUD rectangle.
         */
        public boolean looksRaw(float x, float y) {
            return x > width + 1f || y > height + 1f;
        }
    }

    /** The live surface, or null when there is no game (unit tests, teardown). Guarded. */
    public static Surface surface() {
        try {
            SettingsAPI settings = Global.getSettings();
            if (settings == null) {
                return null;
            }
            return Surface.of(settings.getScreenWidth(), settings.getScreenHeight(),
                    settings.getScreenScaleMult());
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    /**
     * One raw reading as a UI point: the identity when the reading is already UI units (what this
     * engine reports), or divided by the scale when it cannot be. Never throws; a null surface means
     * "no game", and the reading is taken at face value, which is the UI convention.
     */
    public static float[] toUi(Surface surface, float x, float y) {
        if (surface != null && surface.scale() > 1f && surface.looksRaw(x, y)) {
            return new float[]{x / surface.scale(), y / surface.scale()};
        }
        return new float[]{x, y};
    }

    /** True when a raw reading lands inside {@code rect}. Uses the live surface. */
    public static boolean contains(CoopLinkHud.PillRect rect, float x, float y) {
        return contains(rect, surface(), x, y);
    }

    /** True when a raw reading lands inside {@code rect}, in either supported coordinate convention. */
    public static boolean contains(CoopLinkHud.PillRect rect, Surface surface, float x, float y) {
        if (rect == null) {
            return false;
        }
        float[] point = toUi(surface, x, y);
        return rect.contains(point[0], point[1]);
    }

    /**
     * The shared hit test: a hit when either candidate — the pointer the settings report and the
     * click event's own position — lands inside {@code rect} after both are mapped to UI units.
     *
     * <p>Pure: no engine read, so "does this click land on the button" is asserted without GL or a
     * live settings object.
     *
     * @param pointerX {@code SettingsAPI.getMouseX()} as read, or NaN when unavailable
     * @param pointerY {@code SettingsAPI.getMouseY()} as read
     * @param eventX   {@code InputEventAPI.getX()} of the click being tested
     * @param eventY   {@code InputEventAPI.getY()} of the click being tested
     */
    public static boolean isHit(CoopLinkHud.PillRect rect, Surface surface,
                                float pointerX, float pointerY, float eventX, float eventY) {
        if (rect == null) {
            return false;
        }
        return contains(rect, surface, pointerX, pointerY)
                || contains(rect, surface, eventX, eventY);
    }
}
