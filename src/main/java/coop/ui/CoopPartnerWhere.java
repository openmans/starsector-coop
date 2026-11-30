package coop.ui;

/**
 * R8.2 "where is my partner": the one HUD row that answers it, and the data that row is rendered
 * from.
 *
 * <p><b>Where the data comes from.</b> The partner's mirror fleet — the same object that feeds the
 * {@code F9} ship cards and the ally economy panel — read locally. Nothing is sent for this row and
 * nothing is measured: the pump reads the mirror's containing location and position, which arrived
 * with the fleet snapshot the partner already streams. That is why the row is honest about its three
 * possible answers instead of guessing:
 *
 * <ul>
 *   <li><b>Same system, normal space</b> — the system's name and the straight-line distance:
 *   {@code Артур · Al Gebbar · 1 240 su}.</li>
 *   <li><b>Another system</b> — the system's name and "other system" where a distance would be a
 *   lie, because su only mean anything inside one map: {@code Артур · Corvus · другая система}.</li>
 *   <li><b>No mirror at all</b> — the fleet snapshot has not arrived yet, or the partner is somewhere
 *   this engine never spawned a mirror for: {@code Артур · нет данных}.</li>
 * </ul>
 *
 * <p><b>Hyperspace is its own case.</b> Two players in hyperspace share a location but not a frame
 * of reference a distance can be measured in, so the row names it and shows no number.
 *
 * <p>Engine-free and GL-free: {@code CoopNetPump} fills the record and {@link CoopLinkHud} places
 * one line, so every wording decision here is asserted in {@code CoopPartnerWhereTest} with no game
 * running.
 *
 * @param partnerName the other player's display name, as the session knows it; blank falls back
 * @param known       false when no mirror fleet exists to describe - the row then says "no data"
 * @param sameSystem  true when the mirror stands in the local player's own location
 * @param hyperspace  true when that shared location is hyperspace (no distance shown)
 * @param systemName  the mirror's location name; blank reads as "unknown system"
 * @param distanceSu  straight-line distance in su, meaningful only for {@code sameSystem &&
 *                    !hyperspace}
 */
public record CoopPartnerWhere(String partnerName, boolean known, boolean sameSystem,
                               boolean hyperspace, String systemName, float distanceSu) {

    public CoopPartnerWhere {
        partnerName = partnerName == null ? "" : partnerName.trim();
        systemName = systemName == null ? "" : systemName.trim();
        distanceSu = Math.max(0f, distanceSu);
    }

    /** No mirror to read: the session knows the name and nothing else. */
    public static CoopPartnerWhere noMirror(String partnerName) {
        return new CoopPartnerWhere(partnerName, false, false, false, "", 0f);
    }

    /**
     * A mirror that could be read.
     *
     * @param sameSystem whether it stands in the local player's own location
     * @param hyperspace whether that shared location is hyperspace
     * @param distanceSu distance in su; ignored unless the two players share normal space
     */
    public static CoopPartnerWhere at(String partnerName, String systemName, boolean sameSystem,
                                      boolean hyperspace, float distanceSu) {
        return new CoopPartnerWhere(partnerName, true, sameSystem,
                sameSystem && hyperspace, systemName, distanceSu);
    }

    /** True when this row has a number worth drawing. */
    public boolean hasDistance() {
        return known && sameSystem && !hyperspace;
    }

    /** The partner's name, with a neutral fallback when the session carries none. */
    public String displayName() {
        return partnerName.isEmpty() ? CoopUiLang.tr("Partner", "Напарник") : partnerName;
    }

    /**
     * The HUD row. {@code separator} is the HUD's own middle-dot-or-pipe choice (see
     * {@link CoopHudState#SEPARATOR_DOT}), so the row matches the lines above it on a font that
     * cannot draw a middle dot.
     *
     * @return the line, or {@code ""} for {@code null} input (no session - draw nothing)
     */
    public static String format(CoopPartnerWhere where, String separator) {
        if (where == null) {
            return "";
        }
        String sep = separator == null ? CoopHudState.SEPARATOR_DOT : separator;
        String name = where.displayName();
        if (!where.known()) {
            return name + sep + CoopUiLang.tr("no data", "нет данных");
        }
        if (where.sameSystem() && where.hyperspace()) {
            return name + sep + CoopUiLang.tr("hyperspace", "гиперпространство");
        }
        String system = where.systemName().isEmpty()
                ? CoopUiLang.tr("unknown system", "неизвестная система")
                : where.systemName();
        if (where.hasDistance()) {
            return name + sep + system + sep
                    + CoopMapMarkText.distanceSu(where.distanceSu());
        }
        return name + sep + system + sep + CoopUiLang.tr("other system", "другая система");
    }
}
