package coop.combat.live;

/**
 * How a streamed shield sample becomes a drawn shield, kept out of the engine so a report about a
 * vanishing arc can be pinned by a test.
 *
 * <p>The engine's shield is a {@code Shield} whose visible arc is
 * {@code (arc + 10) * unfoldFraction} ({@code Shield.render}); it draws nothing at all when that
 * product is {@code <= 0}. The fraction is what {@code ShieldAPI.setActiveArc} writes, so the one
 * rule this class exists for is: <b>never hand the puppet an arc that draws nothing while the
 * authority says the shield is up.</b>
 *
 * <p>Two cases produced exactly that:
 * <ul>
 *   <li>a 360-degree shield (paragon, omen, apogee, astral, ...) was angle-packed into
 *       {@code [0, 360)} on the wire and arrived as 0 — the "it disappears when it finishes
 *       unfolding" report, because 0 is the only value a full deployment ever has;</li>
 *   <li>the pilot's own click raises the puppet one round trip before the authority's copy does,
 *       and the state frames still in flight describe a shield that is down, i.e. arc 0.</li>
 * </ul>
 *
 * <p>Both are answered here by falling back to what the puppet already draws (its live arc) and
 * then to the hull's full arc, instead of writing the 0 through.
 */
public final class CoopShieldPresentation {

    private CoopShieldPresentation() {
    }

    /**
     * The arc to write into the puppet's shield this state frame.
     *
     * @param streamedArc    the authority's {@code shield.getActiveArc()} (degrees, 0 when down)
     * @param localActiveArc what this puppet currently draws ({@code shield.getActiveArc()})
     * @param maxArc         the hull's own {@code shield.getArc()} (the fully deployed arc)
     */
    static float arcToApply(float streamedArc, float localActiveArc, float maxArc) {
        if (streamedArc > 0f) {
            return streamedArc;
        }
        if (localActiveArc > 0f) {
            return localActiveArc;
        }
        return Math.max(0f, maxArc);
    }

    /**
     * The fraction of the hull's arc that the drawn shield covers. Zero means "nothing is drawn",
     * which is correct only for a shield that is down.
     */
    static float unfoldFraction(float arcToApply, float maxArc) {
        if (maxArc <= 0f) {
            return 0f;
        }
        float fraction = arcToApply / maxArc;
        if (fraction < 0f) {
            return 0f;
        }
        return Math.min(1f, fraction);
    }

    /** Whether the shield is drawn at all — the engine's own {@code (arc + 10) * fraction > 0}. */
    static boolean drawsAnything(float arcToApply, float maxArc) {
        return (arcToApply + 10f) * unfoldFraction(arcToApply, maxArc) > 0f;
    }
}
