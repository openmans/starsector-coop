package coop.combat;

/**
 * Pure decision for the live join path when the partner's battle is known from the wire
 * ({@code BATTLE_BEGIN}) rather than from a local mirror {@code BattleAPI}.
 *
 * <p><b>The defect this exists for (0.7.0-exp.6).</b> {@code BATTLE_BEGIN} carries the place name
 * of the partner's fight, so the R13 join prompt could be raised while this player was still in
 * hyperspace — but with {@code Float.NaN} as the distance, i.e. permanently
 * {@link CoopBattleJoinPrompt#REASON_OUT_OF_RANGE}. The local scan cannot take over after the jump
 * either: it only recognises a partner battle when the partner's <em>mirror fleet</em> carries a
 * {@code BattleAPI}, and a fight running in the partner's own engine never gives the local mirror
 * one. So entering the partner's system changed nothing: the banner stayed "[Подлети ближе]" and
 * the feed still said "бой в другом участке карты".
 *
 * <p>The answer needs one local fact — is this player in the system named by the partner's
 * {@code BATTLE_BEGIN}? — and, when the partner's mirror is readable there, the distance to it so
 * the range gate stays honest. When the player is in the right system but no mirror distance can
 * be measured, the fight is still joinable: the player is in the battle's system and pressing join
 * is still their decision, never an automatic one.
 *
 * <p>Engine-free on purpose: only the two location names and a distance float, so the whole table
 * is a unit test.
 */
public final class CoopBattleJoinArrival {

    /** Where the partner's announced battle is, relative to this player. */
    public enum Relation {
        /** Another system, or hyperspace while the fight is in a system. */
        ELSEWHERE,
        /** In the fight's system and close enough (or distance unmeasurable but here). */
        IN_RANGE,
        /** In the fight's system but farther from the fight than {@code coop.allyJoinRange}. */
        TOO_FAR
    }

    /**
     * @param sameSystem     true when the local player's location is the battle's system
     * @param distanceKnown  true only when {@code distanceSu} is a measured distance to the fight
     * @param distanceSu     the measured distance, or {@code 0} when the distance could not be
     *                       measured but the player is in the battle's system
     */
    public record Decision(Relation relation, boolean sameSystem, boolean distanceKnown,
                           float distanceSu) {

        /** True when the banner's Join action must work. */
        public boolean joinable() {
            return relation == Relation.IN_RANGE;
        }
    }

    private CoopBattleJoinArrival() {
    }

    /**
     * Decides what this player's arrival means for a wire-announced battle.
     *
     * <p>The battle's system is matched by name against this player's own location. A blank battle
     * place (an old peer's frame) falls back to "the partner's mirror stands in my location". When
     * the system matches and the mirror is readable here, the real distance decides in-range vs
     * too-far; when no distance can be read the fight is treated as reachable from this system.
     */
    public static Decision decide(String battleLocationName, String localLocationName,
                                  boolean partnerMirrorHere, float mirrorDistanceSu,
                                  int configuredRangeSu) {
        String battle = clean(battleLocationName);
        String local = clean(localLocationName);
        boolean sameSystem = battle.isEmpty()
                ? partnerMirrorHere
                : !local.isEmpty() && battle.equalsIgnoreCase(local);
        if (!sameSystem) {
            return new Decision(Relation.ELSEWHERE, false, false, Float.NaN);
        }
        boolean distanceKnown = partnerMirrorHere
                && !Float.isNaN(mirrorDistanceSu)
                && mirrorDistanceSu >= 0f
                && mirrorDistanceSu != Float.MAX_VALUE;
        if (!distanceKnown) {
            return new Decision(Relation.IN_RANGE, true, false, 0f);
        }
        boolean inRange = CoopAllyReinforceCoordinator.isWithinJoinRange(
                mirrorDistanceSu, configuredRangeSu);
        return new Decision(inRange ? Relation.IN_RANGE : Relation.TOO_FAR,
                true, true, mirrorDistanceSu);
    }

    /**
     * The legacy wire form: a caller that measured a distance (or passed {@link Float#NaN} when it
     * could not). Kept so the 0.6.6 entry point and its tests mean exactly what they meant.
     */
    public static Decision fromDistance(float distanceSu, int configuredRangeSu) {
        if (Float.isNaN(distanceSu) || distanceSu < 0f || distanceSu == Float.MAX_VALUE) {
            return new Decision(Relation.ELSEWHERE, false, false, Float.NaN);
        }
        boolean inRange = CoopAllyReinforceCoordinator.isWithinJoinRange(
                distanceSu, configuredRangeSu);
        return new Decision(inRange ? Relation.IN_RANGE : Relation.TOO_FAR,
                true, true, distanceSu);
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }
}
