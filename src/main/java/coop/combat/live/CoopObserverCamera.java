package coop.combat.live;

import com.fs.starfarer.api.combat.ViewportAPI;
import org.lwjgl.util.vector.Vector2f;

/**
 * The observer camera's arithmetic, kept free of {@code CombatEngineAPI}: where the viewport has to
 * point and at what zoom, plus a read-back of what the viewport actually accepted.
 *
 * <p><b>Why a rect and not {@code setCenter} + {@code setViewMult}.</b> Vanilla's own camera is one
 * call, {@code engine.setViewport(llx, lly, width, height)}, and {@code CombatViewport.set}
 * re-derives its projection multiplier from the width:
 * {@code viewMult = width * worldXtoScreenX / screenWidth}. The two are therefore one value in two
 * places, and {@code setViewMult} alone breaks the pair: the world window stays as wide as the rect
 * while the projection divides by the new multiplier, so a "zoom" is drawn from the rect's top-left
 * corner instead of around its centre and the ship ends up off-centre. Writing the rect
 * ({@code set(x - w/2, y - h/2, w, h)}) is the shape vanilla itself uses: the centre is exact and the
 * resulting {@code viewMult} is exactly the requested one.
 *
 * <p><b>Zoom direction.</b> {@code viewMult} is world units per screen pixel (the projection is
 * {@code screen = (world - llx) / viewMult}). Smaller means closer. The overview is therefore a
 * <em>larger</em> multiplier than a focused hull, and the old 0.6-vs-1.0 pair was backwards: "the wide
 * shot" was closer than a cockpit view, and every switch zoomed out.
 */
final class CoopObserverCamera {

    /** Wide shot: a whole battle at a glance (about 1.8 screen widths of world). */
    static final float OVERVIEW_VIEW_MULT = 1.8f;
    /**
     * Focused hull: closer than vanilla's default, so a switch reads as a jump and not as a nudge.
     * Vanilla's zoom (1.0) shows one screen width of world; this shows about two thirds of it.
     */
    static final float FOCUS_VIEW_MULT = 0.65f;

    /** A viewport whose read-back differs by more than this did not take the write. */
    static final float VIEW_MULT_TOLERANCE = 0.02f;
    /** World units; a centre off by more than this is not "on the ship" any more. */
    static final float CENTRE_TOLERANCE = 2f;

    private CoopObserverCamera() {
    }

    /** What {@link #apply} wrote and what the viewport reported afterwards. */
    record Applied(float requestedX, float requestedY, float requestedViewMult,
                   float centreX, float centreY, float viewMult,
                   float llx, float lly, float width, float height,
                   boolean externalControl) {

        boolean centreAccepted() {
            return Math.abs(centreX - requestedX) <= CENTRE_TOLERANCE
                    && Math.abs(centreY - requestedY) <= CENTRE_TOLERANCE;
        }

        boolean viewMultAccepted() {
            return Math.abs(viewMult - requestedViewMult) <= VIEW_MULT_TOLERANCE;
        }

        /** True when the viewport is where and how wide we asked it to be. */
        boolean accepted() {
            return externalControl && centreAccepted() && viewMultAccepted();
        }
    }

    /** The multiplier for a focus state; {@code true} = the wide shot. */
    static float viewMultFor(boolean overview) {
        return overview ? OVERVIEW_VIEW_MULT : FOCUS_VIEW_MULT;
    }

    /**
     * Points the viewport at {@code centre} with {@code targetViewMult}. Returns {@code null} when the
     * viewport cannot be read (a proxy, a torn-down arena), which the caller reports once rather than
     * throwing into the frame.
     *
     * <p>The width is scaled, not replaced: {@code width / viewMult} is the number of world units a
     * full screen spans, so scaling both by {@code target / current} produces exactly the target
     * multiplier after {@code set} re-derives it, on any screen scale.
     */
    static Applied apply(ViewportAPI viewport, Vector2f centre, float targetViewMult) {
        if (viewport == null || centre == null || !(targetViewMult > 0f)) {
            return null;
        }
        float current = viewport.getViewMult();
        float width = viewport.getVisibleWidth();
        float height = viewport.getVisibleHeight();
        if (!(current > 0f) || !(width > 0f) || !(height > 0f)) {
            return null;
        }
        float scale = targetViewMult / current;
        float wantedWidth = width * scale;
        float wantedHeight = height * scale;
        if (!(wantedWidth > 0f) || !(wantedHeight > 0f)
                || Float.isInfinite(wantedWidth) || Float.isInfinite(wantedHeight)) {
            return null;
        }
        viewport.set(centre.x - wantedWidth / 2f, centre.y - wantedHeight / 2f,
                wantedWidth, wantedHeight);
        Vector2f appliedCentre = viewport.getCenter();
        return new Applied(centre.x, centre.y, targetViewMult,
                appliedCentre == null ? Float.NaN : appliedCentre.x,
                appliedCentre == null ? Float.NaN : appliedCentre.y,
                viewport.getViewMult(),
                viewport.getLLX(), viewport.getLLY(),
                viewport.getVisibleWidth(), viewport.getVisibleHeight(),
                viewport.isExternalControl());
    }

    /** One line for the log: what was written and what the viewport reports now. */
    static String describe(Applied applied) {
        if (applied == null) {
            return "the viewport could not be read (no centre/zoom was applied)";
        }
        return "centre=(" + format(applied.requestedX()) + ", " + format(applied.requestedY())
                + ") asked-viewMult=" + format(applied.requestedViewMult())
                + " | viewport: centre=(" + format(applied.centreX()) + ", " + format(applied.centreY())
                + ") viewMult=" + format(applied.viewMult())
                + " llx=" + format(applied.llx()) + " lly=" + format(applied.lly())
                + " size=" + format(applied.width()) + "x" + format(applied.height())
                + " externalControl=" + applied.externalControl()
                + (applied.accepted() ? " [accepted]" : " [NOT accepted]");
    }

    /**
     * The same read-back without the external-control verdict, for the pilot camera that is being
     * handed back to vanilla: there {@code externalControl=false} is the expected state, not a refusal.
     */
    static String describeCentreAndZoom(Applied applied) {
        if (applied == null) {
            return "the viewport could not be read";
        }
        return "centre=(" + format(applied.centreX()) + ", " + format(applied.centreY())
                + ") viewMult=" + format(applied.viewMult());
    }

    private static String format(float value) {
        return String.format(java.util.Locale.ROOT, "%.1f", value);
    }
}
