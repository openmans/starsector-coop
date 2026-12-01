package coop.combat;

import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.config.CoopOptionsRegistry;
import coop.config.CoopOptionsStore;

/**
 * Which hulls of a partner's mirrored campaign fleet actually enter a shared battle.
 *
 * <p>The ally-join path deploys the partner's mirror one hull at a time through
 * {@code CombatFleetManagerAPI.spawnFleetMember} (see
 * {@link CoopBattleBridge#deployPartnerMirrorIfMissing}). That list is the partner's <em>campaign</em>
 * fleet, so it is the whole fleet as they fly it - freighters, tankers and other civilian hulls
 * included. A battle is no place for those: an AI-flown Atlas parked in the line of fire is a free
 * kill, and losing one costs the partner a cargo hold they never chose to risk.
 *
 * <p>{@link Mode#COMBAT} (the shipped default) keeps every {@link FleetMemberAPI#isCivilian()} hull
 * in the campaign and deploys only the warships; {@link Mode#ALL} is the pre-option behaviour - the
 * whole fleet, mothballed hulls aside. The choice is local: it comes from this install's option
 * stack ({@code coop.allyDeployShips}) and is never sent to the partner.
 *
 * <p>The decision itself is {@link #shouldDeploy(boolean, boolean, Mode)}: booleans in, boolean out,
 * no engine class touched, so the whole truth table is unit-tested headless. The
 * {@link FleetMemberAPI} overload is the same rule with the two engine flags read defensively.
 */
public final class CoopAllyDeployFilter {

    private CoopAllyDeployFilter() {
    }

    /** What {@code coop.allyDeployShips} says: deploy the warships, or the whole fleet. */
    public enum Mode {
        /** Warships only; civilian hulls stay in the partner's campaign fleet. The default. */
        COMBAT("combat"),
        /** Every hull that is not mothballed. The behaviour before this option existed. */
        ALL("all");

        private final String optionValue;

        Mode(String optionValue) {
            this.optionValue = optionValue;
        }

        /** The canonical string this mode is stored and shown as. */
        public String optionValue() {
            return optionValue;
        }

        /**
         * The mode {@code raw} names, case-insensitively. Anything unrecognised - null, blank, a
         * typo, a value from a newer build - reads as {@link #COMBAT}: the safe direction, because
         * the mistake then leaves a freighter at home instead of throwing it into a fight.
         */
        public static Mode of(String raw) {
            if (raw != null) {
                String trimmed = raw.trim();
                for (Mode mode : values()) {
                    if (mode.optionValue.equalsIgnoreCase(trimmed)) {
                        return mode;
                    }
                }
            }
            return COMBAT;
        }
    }

    /** The local option this filter is the consumer of. */
    public static final String OPTION_KEY = CoopOptionsRegistry.ALLY_DEPLOY_SHIPS;

    /**
     * The mode this install is configured for, read from the option stack every call (so a change
     * from the options page applies to the next deployment without a relaunch). Never throws and
     * never returns null: outside a running game, or with an unreadable settings file, the store
     * resolves to the registry default, and any failure at all falls back to {@link Mode#COMBAT}.
     */
    public static Mode configuredMode() {
        try {
            return Mode.of(CoopOptionsStore.system().string(OPTION_KEY));
        } catch (RuntimeException | LinkageError ex) {
            return Mode.COMBAT;
        }
    }

    /**
     * The whole rule, as a function of two flags: a mothballed hull never deploys (it is not a ship
     * in service on either side of this decision), and a civilian hull deploys only in
     * {@link Mode#ALL}.
     */
    public static boolean shouldDeploy(boolean mothballed, boolean civilian, Mode mode) {
        return !mothballed && !(keepsCivilianHulls(mode) && civilian);
    }

    /** True when this mode is the one that leaves civilian hulls in the campaign. */
    public static boolean keepsCivilianHulls(Mode mode) {
        return mode != Mode.ALL;
    }

    /**
     * {@link #shouldDeploy(boolean, boolean, Mode)} for a real member.
     *
     * <p>Fails in opposite directions on purpose. An {@code isMothballed()} that throws counts as
     * mothballed, which is what the deploy loop has always done: not spawning a hull the engine
     * cannot vouch for. An {@code isCivilian()} that throws counts as <em>not</em> civilian, i.e. the
     * hull deploys: dropping a warship out of a fight because one flag misbehaved is a much worse
     * failure than letting a freighter join one.
     */
    public static boolean shouldDeploy(FleetMemberAPI member, Mode mode) {
        if (member == null) {
            return false;
        }
        return shouldDeploy(isMothballed(member), isCivilian(member), mode);
    }

    /** {@link FleetMemberAPI#isMothballed()} defensively: a member we cannot question is skipped. */
    public static boolean isMothballed(FleetMemberAPI member) {
        try {
            return member == null || member.isMothballed();
        } catch (RuntimeException | LinkageError ex) {
            return true;
        }
    }

    /**
     * {@link FleetMemberAPI#isCivilian()} defensively. A member we cannot question reads as a
     * warship, so the deploy loop keeps it - see {@link #shouldDeploy(FleetMemberAPI, Mode)}.
     */
    public static boolean isCivilian(FleetMemberAPI member) {
        if (member == null) {
            return false;
        }
        try {
            return member.isCivilian();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }
}
