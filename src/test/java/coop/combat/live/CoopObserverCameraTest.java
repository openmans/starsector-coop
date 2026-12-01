package coop.combat.live;

import com.fs.starfarer.api.combat.ViewportAPI;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.vector.Vector2f;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The observer camera's arithmetic: the rect has to put the requested world point in the middle of
 * the screen, and the zoom has to survive {@code CombatViewport.set} — the shipped 0.4.4 build wrote
 * {@code setCenter} and then {@code setViewMult}, which leaves the rect and the projection multiplier
 * disagreeing, so a "switch" was drawn from the rect's corner and every zoom direction was backwards.
 */
class CoopObserverCameraTest {

    private static final float SCREEN_WIDTH = 1920f;
    private static final float SCREEN_HEIGHT = 1080f;

    @Test
    void theRequestedPointEndsUpExactlyInTheMiddleOfTheViewport() {
        FakeViewport vp = new FakeViewport(SCREEN_WIDTH, SCREEN_HEIGHT);

        CoopObserverCamera.Applied applied = CoopObserverCamera.apply(vp, new Vector2f(1500f, -700f), 0.65f);

        assertNotNull(applied);
        assertTrue(applied.accepted(), "the viewport must report the requested centre and zoom");
        assertEquals(1500f, vp.getCenter().x, 0.01f);
        assertEquals(-700f, vp.getCenter().y, 0.01f);
        assertEquals(0.65f, vp.getViewMult(), 0.001f);
        // world window = 1920 * 0.65 wide, split evenly around the centre
        assertEquals(1500f - 1920f * 0.65f / 2f, vp.getLLX(), 0.01f);
        assertEquals(-700f - 1080f * 0.65f / 2f, vp.getLLY(), 0.01f);
    }

    @Test
    void theZoomIsWrittenThroughTheRectSoTheMultiplierAndTheWindowAgree() {
        FakeViewport vp = new FakeViewport(SCREEN_WIDTH, SCREEN_HEIGHT);

        CoopObserverCamera.apply(vp, new Vector2f(0f, 0f), 1.8f);

        assertEquals(1.8f, vp.getViewMult(), 0.001f);
        assertEquals(SCREEN_WIDTH * 1.8f, vp.getVisibleWidth(), 0.01f,
                "viewMult is derived from the width, so the width must be the zoomed world window");
        assertEquals(SCREEN_HEIGHT * 1.8f, vp.getVisibleHeight(), 0.01f);
        assertEquals(16f / 9f, vp.getVisibleWidth() / vp.getVisibleHeight(), 0.001f,
                "the zoom must not squash the aspect");
    }

    @Test
    void theOverviewIsWiderThanAFocusedHullAndBothLandOnTheShip() {
        assertTrue(CoopObserverCamera.OVERVIEW_VIEW_MULT > CoopObserverCamera.FOCUS_VIEW_MULT,
                "a wide shot is zoomed out further than a cockpit view (larger = more world per pixel)");
        assertEquals(CoopObserverCamera.OVERVIEW_VIEW_MULT, CoopObserverCamera.viewMultFor(true));
        assertEquals(CoopObserverCamera.FOCUS_VIEW_MULT, CoopObserverCamera.viewMultFor(false));

        FakeViewport vp = new FakeViewport(SCREEN_WIDTH, SCREEN_HEIGHT);
        CoopObserverCamera.Applied overview =
                CoopObserverCamera.apply(vp, new Vector2f(5000f, 6000f), CoopObserverCamera.viewMultFor(true));
        float wideWidth = vp.getVisibleWidth();
        CoopObserverCamera.Applied focus =
                CoopObserverCamera.apply(vp, new Vector2f(5200f, 6100f), CoopObserverCamera.viewMultFor(false));

        assertTrue(overview.accepted());
        assertTrue(focus.accepted());
        assertTrue(vp.getVisibleWidth() < wideWidth, "focusing must zoom in, not out");
        assertEquals(5200f, vp.getCenter().x, 0.01f);
        assertEquals(6100f, vp.getCenter().y, 0.01f);
        assertEquals(CoopObserverCamera.FOCUS_VIEW_MULT, vp.getViewMult(), 0.001f);
    }

    @Test
    void aSecondFrameOnTheSameFocusIsANoOpInZoomAndKeepsTheCentre() {
        FakeViewport vp = new FakeViewport(SCREEN_WIDTH, SCREEN_HEIGHT);
        CoopObserverCamera.apply(vp, new Vector2f(100f, 200f), 0.65f);
        float width = vp.getVisibleWidth();

        CoopObserverCamera.Applied again = CoopObserverCamera.apply(vp, new Vector2f(100f, 200f), 0.65f);

        assertTrue(again.accepted());
        assertEquals(width, vp.getVisibleWidth(), 0.01f);
        assertEquals(0.65f, vp.getViewMult(), 0.001f);
    }

    @Test
    void aViewportThatIgnoresTheWriteIsReportedInsteadOfLookingLikeASuccess() {
        StubbornViewport vp = new StubbornViewport(SCREEN_WIDTH, SCREEN_HEIGHT);

        CoopObserverCamera.Applied applied = CoopObserverCamera.apply(vp, new Vector2f(0f, 0f), 0.65f);

        assertNotNull(applied);
        assertFalse(applied.accepted(), "a viewport that kept its old centre was not moved");
        assertTrue(CoopObserverCamera.describe(applied).contains("NOT accepted"),
                "the log line has to say that the viewport refused the write");
    }

    @Test
    void externalControlIsPartOfAcceptance() {
        FakeViewport vp = new FakeViewport(SCREEN_WIDTH, SCREEN_HEIGHT);
        vp.setExternalControl(false);

        CoopObserverCamera.Applied applied = CoopObserverCamera.apply(vp, new Vector2f(0f, 0f), 0.65f);

        assertNotNull(applied);
        assertFalse(applied.accepted(),
                "without external control vanilla overwrites the rect every frame, so the write is not effective");
    }

    @Test
    void anUnreadableViewportIsHandledInsteadOfThrowing() {
        assertNull(CoopObserverCamera.apply(null, new Vector2f(0f, 0f), 0.65f));
        FakeViewport empty = new FakeViewport(0f, 0f);
        assertNull(CoopObserverCamera.apply(empty, new Vector2f(0f, 0f), 0.65f),
                "a viewport with no size cannot be aimed");
    }

    // ---- a viewport with the real CombatViewport's set()/<-> centre relation ----------------------

    private static class FakeViewport implements ViewportAPI {
        private float llx;
        private float lly;
        private float visibleWidth;
        private float visibleHeight;
        private float viewMult = 1f;
        private float alphaMult = 1f;
        private boolean externalControl = true;
        private boolean everythingNearViewport;

        FakeViewport(float width, float height) {
            this.visibleWidth = width;
            this.visibleHeight = height;
            this.viewMult = width / SCREEN_WIDTH; // CombatViewport's constructor: w * worldToScreen / screen
            if (!(viewMult > 0f)) {
                viewMult = 1f;
            }
        }

        @Override
        public void set(float x, float y, float width, float height) {
            this.llx = x;
            this.lly = y;
            this.visibleWidth = width;
            this.visibleHeight = height;
            this.viewMult = width * 1f / SCREEN_WIDTH;
        }

        @Override
        public Vector2f getCenter() {
            return new Vector2f(llx + visibleWidth / 2f, lly + visibleHeight / 2f);
        }

        @Override public boolean isNearViewport(Vector2f point, float pad) { return true; }
        @Override public float getLLX() { return llx; }
        @Override public float getLLY() { return lly; }
        @Override public float getVisibleWidth() { return visibleWidth; }
        @Override public float getVisibleHeight() { return visibleHeight; }
        @Override public float getWorldXtoScreenX() { return 1f; }
        @Override public float getWorldYtoScreenY() { return 1f; }
        @Override public float getViewMult() { return viewMult; }
        @Override public float getAlphaMult() { return alphaMult; }
        @Override public float convertScreenXToWorldX(float x) { return x / 1f * viewMult + llx; }
        @Override public float convertScreenYToWorldY(float y) { return y / 1f * viewMult + lly; }
        @Override public float convertWorldXtoScreenX(float x) { return (x - llx) / viewMult; }
        @Override public float convertWorldYtoScreenY(float y) { return (y - lly) / viewMult; }
        @Override public float convertWorldWidthToScreenWidth(float w) { return w / viewMult; }
        @Override public float convertWorldHeightToScreenHeight(float h) { return h / viewMult; }
        @Override public float convertScreenWidthToWorldWidth(float w) { return w * viewMult; }
        @Override public float convertScreenHeightToWorldHeight(float h) { return h * viewMult; }
        @Override public void setViewMult(float value) { this.viewMult = value; }
        @Override public boolean isExternalControl() { return externalControl; }
        @Override public void setExternalControl(boolean value) { this.externalControl = value; }
        @Override public void setCenter(Vector2f centre) {
            set(centre.x - visibleWidth / 2f, centre.y - visibleHeight / 2f, visibleWidth, visibleHeight);
        }
        @Override public void setAlphaMult(float value) { this.alphaMult = value; }
        @Override public boolean isEverythingNearViewport() { return everythingNearViewport; }
        @Override public void setEverythingNearViewport(boolean value) { this.everythingNearViewport = value; }
    }

    /** A viewport that reports success from its setters but keeps its old rect, like a proxy. */
    private static final class StubbornViewport extends FakeViewport {
        StubbornViewport(float width, float height) {
            super(width, height);
        }

        @Override
        public void set(float x, float y, float width, float height) {
            // deliberately ignored
        }
    }
}
