package coop.ui;

/**
 * R8.5 "where is he right now": the location half of a shared-pause explanation.
 *
 * <p><b>Why a value with a wire form.</b> The pause intent is built on the guest's campaign thread
 * and rendered on the host's HUD, so the location has to survive a frame. A plain formatted string
 * would bake the sender's language into the receiver's banner ({@code "станция «X»"} arriving on an
 * English client), which is exactly the mistake the reason/target split already avoids. The wire
 * form is therefore a token - {@code station:&lt;name&gt;}, {@code system:&lt;name&gt;},
 * {@code hyperspace} - and every player-facing word is chosen here, on the reading side.
 *
 * <p><b>Three shapes, matching the roadmap.</b>
 * <ul>
 *   <li>{@code Артур · станция «Кумовская верфь»} - docked, so the station is the useful answer;</li>
 *   <li>{@code Артур · Al Gebbar} - flying in a system, named bare like a place;</li>
 *   <li>{@code Артур · гиперпространство} - between systems, where no system name is true.</li>
 * </ul>
 *
 * <p>Pure: no engine calls and no logging. {@code CoopNetPump} reads the fleet's containing location
 * and hands the token over; the banner formats it. A name containing a colon is preserved because
 * only the first colon is a separator, and a blank name degrades to "unknown" rather than to a
 * dangling word.
 */
public record CoopPausePlace(Kind kind, String name) {

    /** What the location is. Ordered from least to most specific; only {@link #STATION} names a target. */
    public enum Kind {
        /** Could not be read; the banner omits the segment rather than guessing. */
        UNKNOWN,
        /** Between systems. */
        HYPERSPACE,
        /** A star system, normal space. */
        SYSTEM,
        /** Docked at a market/station. */
        STATION
    }

    /** Wire token for hyperspace; no name follows it. */
    public static final String WIRE_HYPERSPACE = "hyperspace";
    /** Wire prefix for a system name. */
    public static final String WIRE_SYSTEM = "system:";
    /** Wire prefix for a station/market name. */
    public static final String WIRE_STATION = "station:";

    public CoopPausePlace {
        kind = kind == null ? Kind.UNKNOWN : kind;
        name = name == null ? "" : name.trim();
        if (kind == Kind.UNKNOWN) {
            name = "";
        }
    }

    /** Nothing readable: the banner says who and why, and nothing about where. */
    public static CoopPausePlace unknown() {
        return new CoopPausePlace(Kind.UNKNOWN, "");
    }

    public static CoopPausePlace hyperspace() {
        return new CoopPausePlace(Kind.HYPERSPACE, "");
    }

    public static CoopPausePlace system(String name) {
        return new CoopPausePlace(Kind.SYSTEM, name);
    }

    public static CoopPausePlace station(String name) {
        return new CoopPausePlace(Kind.STATION, name);
    }

    /** True when there is a segment worth drawing. */
    public boolean known() {
        return kind == Kind.HYPERSPACE
                || ((kind == Kind.SYSTEM || kind == Kind.STATION) && !name.isEmpty());
    }

    /**
     * The localized banner segment, or {@code ""} when nothing is known. A station is quoted the way
     * the rest of the coop wording quotes named entities; a system is written bare, because that is
     * how a place name reads in a sentence.
     */
    public String label() {
        return switch (kind) {
            case UNKNOWN -> "";
            case HYPERSPACE -> CoopUiLang.tr("hyperspace", "гиперпространство");
            case SYSTEM -> name;
            case STATION -> name.isEmpty()
                    ? CoopUiLang.tr("station", "станция")
                    : CoopUiLang.tr("station \"" + name + "\"", "станция «" + name + "»");
        };
    }

    /** The wire token; {@code ""} for unknown, so a frame built without a place stays byte-identical. */
    public String toWire() {
        return switch (kind) {
            case UNKNOWN -> "";
            case HYPERSPACE -> WIRE_HYPERSPACE;
            case SYSTEM -> name.isEmpty() ? "" : WIRE_SYSTEM + name;
            case STATION -> name.isEmpty() ? "" : WIRE_STATION + name;
        };
    }

    /**
     * Tolerant decode of the optional {@code where} field. An unrecognised token is
     * {@link Kind#UNKNOWN} - a newer peer's vocabulary must degrade to "no location", never to an
     * exception on the pause path or to a made-up system name.
     */
    public static CoopPausePlace fromWire(String raw) {
        if (raw == null) {
            return unknown();
        }
        String value = raw.trim();
        if (value.isEmpty()) {
            return unknown();
        }
        if (WIRE_HYPERSPACE.equalsIgnoreCase(value)) {
            return hyperspace();
        }
        if (value.regionMatches(true, 0, WIRE_STATION, 0, WIRE_STATION.length())) {
            String name = value.substring(WIRE_STATION.length()).trim();
            return name.isEmpty() ? unknown() : station(name);
        }
        if (value.regionMatches(true, 0, WIRE_SYSTEM, 0, WIRE_SYSTEM.length())) {
            String name = value.substring(WIRE_SYSTEM.length()).trim();
            return name.isEmpty() ? unknown() : system(name);
        }
        return unknown();
    }

    /**
     * True when this place already names the target the reason would repeat. A trade pause at
     * {@code Jangala} carries both {@code where=station:Jangala} and {@code target=Jangala}, and
     * printing both reads "станция «Jangala» · торговля со станцией «Jangala»".
     */
    public boolean namesSameAs(String target) {
        if (kind != Kind.STATION || name.isEmpty() || target == null) {
            return false;
        }
        return name.equalsIgnoreCase(target.trim());
    }
}
