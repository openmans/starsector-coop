package coop.ui;

/**
 * R8.2 "where is my partner": the one HUD row that answers it, and the data that row is rendered
 * from.
 *
 * <p><b>Where the data comes from.</b> The partner's mirror fleet — the same object that feeds the
 * {@code F9} ship cards and the ally economy panel — read locally. Nothing is sent for this row and
 * nothing is measured: the pump reads the mirror's containing location and position, which arrived
 * with the fleet snapshot the partner already streams. That is why the row is honest about its
 * possible answers instead of guessing:
 *
 * <ul>
 *   <li><b>Same system, normal space</b> — the system's name and the straight-line distance:
 *   {@code Артур · Al Gebbar · 1 240 su}.</li>
 *   <li><b>Another system</b> — the system's name and "other system" where a distance would be a
 *   lie, because su only mean anything inside one map: {@code Артур · Corvus · другая система}.</li>
 *   <li><b>In a battle this player is not in</b> — the system and the fact of the fight, which is
 *   more use than a distance to a fleet that is not flying anywhere:
 *   {@code Артур · Al Gebbar · в бою}.</li>
 *   <li><b>No mirror, location known</b> — the system the partner's own world fingerprint named, and
 *   the snapshot that is missing: {@code Banan · Jangala · экономика недоступна}.</li>
 *   <li><b>No mirror, location unknown</b> — the name and the same reason, never a bare "no data":
 *   {@code Артур · флот не синхронизирован}.</li>
 * </ul>
 *
 * <p><b>Hyperspace is its own case.</b> Two players in hyperspace share a location but not a frame
 * of reference a distance can be measured in, so the row names it and shows no number.
 *
 * <p><b>Never a blank.</b> "no data" told a player nothing: it reads the same whether the fleet
 * snapshot is one second late, whether the partner is parked in a system this engine never placed a
 * mirror in, or whether the economy stream alone is down. {@link Missing} says which of those it is,
 * in the same short line, so the row always carries his whereabouts <em>and</em> what is absent.
 *
 * <p>Engine-free and GL-free: {@code CoopNetPump} fills the record and {@link CoopLinkHud} places
 * one line, so every wording decision here is asserted in {@code CoopPartnerWhereTest} with no game
 * running.
 *
 * @param partnerName the other player's display name, as the session knows it; blank falls back
 * @param known       true when a mirror fleet could be read - the row then describes the fleet
 * @param sameSystem  true when the mirror stands in the local player's own location
 * @param hyperspace  true when the location this row describes is hyperspace - the shared one when
 *                    the mirror could be read, the one the partner's fingerprint named otherwise
 *                    (no distance is ever drawn there)
 * @param systemName  the mirror's location name, or the last one the partner's world fingerprint
 *                    named when there is no mirror; blank reads as "unknown system"
 * @param distanceSu  straight-line distance in su, meaningful only for {@code sameSystem &&
 *                    !hyperspace}
 * @param inBattle    true when the mirror stands in a battle this player is not part of
 * @param missing     why the row carries no readings; never null, and only {@link Missing#NONE}
 *                    when {@code known}
 */
public record CoopPartnerWhere(String partnerName, boolean known, boolean sameSystem,
                               boolean hyperspace, String systemName, float distanceSu,
                               boolean inBattle, Missing missing) {

    /**
     * The snapshot that is not there, in the two words the row has room for. A mirror that could be
     * read carries neither: its numbers are its own.
     *
     * <p>Both wordings live on the constant and {@link CoopUiLang#tr} is applied at render time, so a
     * language switch mid-session re-renders instead of freezing the first one.
     */
    public enum Missing {
        /** Nothing is absent. */
        NONE("", ""),
        /** No fleet snapshot has arrived for this partner, so there is no mirror to read. */
        FLEET_SNAPSHOT("no fleet snapshot", "флот не синхронизирован"),
        /** The ally economy stream is down or stale, so the partner's numbers are not current. */
        ECONOMY("economy unavailable", "экономика недоступна");

        private final String en;
        private final String ru;

        Missing(String en, String ru) {
            this.en = en;
            this.ru = ru;
        }

        /** English wording. */
        public String en() {
            return en;
        }

        /** Russian wording. */
        public String ru() {
            return ru;
        }

        /** True for a reason worth printing; {@link #NONE} is not. */
        public boolean present() {
            return this != NONE;
        }
    }

    public CoopPartnerWhere {
        partnerName = partnerName == null ? "" : partnerName.trim();
        systemName = systemName == null ? "" : systemName.trim();
        distanceSu = Math.max(0f, distanceSu);
        // A row without a mirror always has a reason: "!known && NONE" would be exactly the bare
        // "no data" this record exists to remove, so it cannot be built.
        if (!known && (missing == null || missing == Missing.NONE)) {
            missing = Missing.FLEET_SNAPSHOT;
        }
        if (missing == null) {
            missing = Missing.NONE;
        }
    }

    /**
     * No mirror to read and no location either: the session knows the name and the reason, and
     * nothing else. The shortest form, for callers that know nothing about the partner's location.
     */
    public static CoopPartnerWhere noMirror(String partnerName) {
        return new CoopPartnerWhere(partnerName, false, false, false, "", 0f, false,
                Missing.FLEET_SNAPSHOT);
    }

    /**
     * No mirror, but the whereabouts are still known from another snapshot: the location the
     * partner's last world fingerprint named, plus which snapshot is missing.
     *
     * @param systemName the location the partner last named; blank means "unknown system"
     * @param sameSystem whether that location is the local player's own
     * @param hyperspace whether it is hyperspace
     * @param missing    the snapshot that is absent; {@link Missing#FLEET_SNAPSHOT} when null
     */
    public static CoopPartnerWhere unsynced(String partnerName, String systemName,
                                            boolean sameSystem, boolean hyperspace,
                                            Missing missing) {
        return new CoopPartnerWhere(partnerName, false, sameSystem,
                hyperspace, systemName, 0f, false, missing);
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
        return at(partnerName, systemName, sameSystem, hyperspace, distanceSu, false);
    }

    /** A mirror that could be read, possibly mid-battle. */
    public static CoopPartnerWhere at(String partnerName, String systemName, boolean sameSystem,
                                      boolean hyperspace, float distanceSu, boolean inBattle) {
        return new CoopPartnerWhere(partnerName, true, sameSystem,
                sameSystem && hyperspace, systemName, distanceSu, inBattle, Missing.NONE);
    }

    /**
     * A partner known from the wire to be fighting in {@code systemName}, with no readable mirror
     * (the flight snapshot of a partner inside its own battle can be missing, and its local mirror
     * never carries the partner's own-engine {@code BattleAPI}). The row must still name the
     * system and the fight instead of falling back to a snapshot-reason line.
     */
    public static CoopPartnerWhere inBattleAt(String partnerName, String systemName,
                                              boolean sameSystem, boolean hyperspace) {
        return new CoopPartnerWhere(partnerName, false, sameSystem,
                hyperspace, systemName, 0f, true, Missing.FLEET_SNAPSHOT);
    }

    /** True when this row has a number worth drawing. */
    public boolean hasDistance() {
        return known && sameSystem && !hyperspace && !inBattle;
    }

    /** True when the row has a reason to print instead of readings: no mirror, so no numbers. */
    public boolean hasReason() {
        return !known && missing.present();
    }

    /** The partner's name, with a neutral fallback when the session carries none. */
    public String displayName() {
        return partnerName.isEmpty() ? CoopUiLang.tr("Partner", "Напарник") : partnerName;
    }

    /** The system's name, or "unknown system" when the row has none. */
    public String displaySystem() {
        return systemName.isEmpty()
                ? CoopUiLang.tr("unknown system", "неизвестная система")
                : systemName;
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
        if (where.inBattle()) {
            // The fight is the location worth naming, mirror or not: a partner in a battle this
            // player is not in is never described by a distance or a missing-snapshot reason.
            return name + sep + where.displaySystem() + sep + CoopUiLang.tr("in battle", "в бою");
        }
        if (!where.known()) {
            String reason = CoopUiLang.tr(where.missing().en(), where.missing().ru());
            if (where.hyperspace()) {
                return name + sep + CoopUiLang.tr("hyperspace", "гиперпространство")
                        + sep + reason;
            }
            if (where.systemName().isEmpty()) {
                return name + sep + reason;
            }
            return name + sep + where.displaySystem() + sep + reason;
        }
        if (where.sameSystem() && where.hyperspace()) {
            return name + sep + CoopUiLang.tr("hyperspace", "гиперпространство");
        }
        String system = where.displaySystem();
        if (where.inBattle()) {
            return name + sep + system + sep + CoopUiLang.tr("in battle", "в бою");
        }
        if (where.hasDistance()) {
            return name + sep + system + sep
                    + CoopMapMarkText.distanceSu(where.distanceSu());
        }
        return name + sep + system + sep + CoopUiLang.tr("other system", "другая система");
    }
}
