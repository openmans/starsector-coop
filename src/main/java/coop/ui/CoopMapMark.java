package coop.ui;

import coop.net.CoopMessages;

/**
 * R8.1: one spot the partner marked, as this side can describe it — the system it is in, whether
 * that is the system the local player is standing in, and (only when it is) the distance and the
 * bearing from the local fleet.
 *
 * <p><b>Why a view and not the raw message.</b> {@link CoopMessages.MapMark} is the wire's own
 * shape: an id, a position and a name. What a HUD row needs is the answer to "how do I get there from
 * here", which is the receiver's geometry, not the sender's — so the conversion happens once, here,
 * as a pure function of the mark and the local player's own position. That is what lets the distance,
 * the bearing and the three "this is not on my map" cases be asserted without a game.
 *
 * <p><b>How long it lives.</b> {@link #TTL_MILLIS}: a mark is "look at this" while the players are
 * still thinking about it. Five minutes is long enough for a jump and a refuel, short enough that a
 * mark from an hour ago is not drawn as if it were current.
 *
 * <p><b>Where it is not on the map.</b> A mark in another system has no bearing and no distance in
 * su — those are numbers inside one map — so the view carries the system's name and nothing else.
 * Hyperspace is the same problem with a shared id, and is treated the same way.
 *
 * Engine-free: the local fleet's location and position arrive as an {@link Owner} the pump fills.
 */
public final class CoopMapMark {

    /** How long a received mark stays on the HUD. */
    public static final long TTL_MILLIS = 5L * 60_000L;

    /** Sent once a mark has no name; a mark is a place, not necessarily a named one. */
    public static final String UNNAMED_LABEL_EN = "marked spot";
    public static final String UNNAMED_LABEL_RU = "отмеченная точка";

    /**
     * The local player's own frame of reference: where the fleet stands, in what location, and
     * whether that location is hyperspace. Filled by the pump on the frame the HUD asks.
     */
    public record Owner(String locationId, String locationName, boolean hyperspace,
                        float x, float y) {
        public Owner {
            locationId = locationId == null ? "" : locationId;
            locationName = locationName == null ? "" : locationName;
        }
    }

    /**
     * A mark as this side sees it.
     *
     * @param senderName       who pressed the key, as the mark itself carried it
     * @param label            what they called the spot; blank means "marked spot"
     * @param systemName       the name of the system the mark is in, or blank when unknown
     * @param sameSystem       true when the mark is in the local player's own location
     * @param hyperspace       true when that shared location is hyperspace
     * @param distanceSu       distance from the local fleet in su; ignored unless {@link #hasBearing}
     * @param bearingDegrees   heading from the local fleet to the mark, 0 = north, clockwise; -1
     *                         when there is no shared map to head across
     * @param receivedAtMillis wall clock of the local reception, for the TTL
     */
    public record View(String senderName, String label, String systemName, boolean sameSystem,
                       boolean hyperspace, float distanceSu, float bearingDegrees,
                       long receivedAtMillis) {

        public View {
            senderName = senderName == null ? "" : senderName.trim();
            label = label == null ? "" : label.trim();
            systemName = systemName == null ? "" : systemName.trim();
            distanceSu = Math.max(0f, distanceSu);
        }

        /** True when an arrow and a distance mean something: one shared, non-hyperspace map. */
        public boolean hasBearing() {
            return sameSystem && !hyperspace && bearingDegrees >= 0f;
        }

        /** The mark's name in the current UI language. */
        public String displayLabel() {
            return label.isEmpty()
                    ? CoopUiLang.tr(UNNAMED_LABEL_EN, UNNAMED_LABEL_RU)
                    : label;
        }
    }

    /**
     * Converts a received mark into this side's view of it.
     *
     * <p>Pure arithmetic on the two positions; the only "decision" it makes is whether a distance is
     * a meaningful thing to show, and that is exactly the equality of the two location ids.
     *
     * @param mark         the decoded wire body, or null (answers null)
     * @param own          the local fleet, or null (answers null - nothing to measure from)
     * @param markSystemName the marked location's display name as this side resolved it, or blank
     * @param nowMillis    local reception time
     */
    public static View view(CoopMessages.MapMark mark, Owner own, String markSystemName,
                            long nowMillis) {
        if (mark == null || own == null) {
            return null;
        }
        boolean same = !own.locationId().isEmpty() && own.locationId().equals(mark.locationId());
        float distance = 0f;
        float bearing = -1f;
        if (same && !own.hyperspace()) {
            float dx = mark.x() - own.x();
            float dy = mark.y() - own.y();
            distance = (float) Math.sqrt((double) dx * dx + (double) dy * dy);
            // atan2(dx, dy): 0 degrees is north (+y, which is up on the campaign map) and the angle
            // grows clockwise, which is the direction a compass arrow is drawn in.
            double degrees = Math.toDegrees(Math.atan2(dx, dy));
            if (degrees < 0) {
                degrees += 360.0;
            }
            bearing = (float) degrees;
        }
        String system = same && !own.locationName().isEmpty()
                ? own.locationName()
                : (markSystemName == null ? "" : markSystemName);
        return new View(mark.senderName(), mark.label(), system, same,
                same && own.hyperspace(), distance, bearing, nowMillis);
    }

    /** True while a view received at {@code receivedAtMillis} is still current at {@code nowMillis}. */
    public static boolean isFresh(long receivedAtMillis, long nowMillis) {
        return receivedAtMillis > 0L && nowMillis - receivedAtMillis < TTL_MILLIS;
    }

    private CoopMapMark() {
    }
}
