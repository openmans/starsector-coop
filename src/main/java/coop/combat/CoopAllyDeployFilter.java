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

    /**
     * How many of the partner's deployable hulls enter the fight — the answered question from the
     * reinforcement prompt ("only the flagship" vs "the whole combat fleet"). {@link #WHOLE_FLEET}
     * is the wire default, so a reply from a peer that never asked (or an old build that sends no
     * scope field at all) behaves exactly as before this choice existed.
     */
    public enum ShipScope {
        /** Exactly one hull: the partner's flagship, else the first deployable ship. */
        FLAGSHIP_ONLY("flagship"),
        /** Every deployable hull, still governed by {@link Mode} for civilian ships. */
        WHOLE_FLEET("fleet");

        private final String optionValue;

        ShipScope(String optionValue) {
            this.optionValue = optionValue;
        }

        /** The canonical string this scope is stored and shown as. */
        public String optionValue() {
            return optionValue;
        }

        /**
         * The scope {@code raw} names, case-insensitively. Anything unrecognised — null, blank, an
         * unknown value from a newer build — reads as {@link #WHOLE_FLEET}: that is the historical
         * behaviour and the safe default for a wire that must never silently shrink a partner's
         * battle.
         */
        public static ShipScope of(String raw) {
            if (raw != null) {
                String trimmed = raw.trim();
                for (ShipScope scope : values()) {
                    if (scope.optionValue.equalsIgnoreCase(trimmed) || scope.name().equalsIgnoreCase(trimmed)) {
                        return scope;
                    }
                }
            }
            return WHOLE_FLEET;
        }
    }

    /**
     * One hull of the partner's mirror fleet, as the selection policy sees it: no engine class
     * involved, so the whole rule is unit-testable headless. {@code hullId} is what a one-ship reply
     * carries (a hull id survives the mirror rebuild; the engine member id does not).
     */
    public record Candidate(String memberId, String hullId, boolean flagship, boolean mothballed,
                            boolean civilian) {
        public Candidate {
            memberId = memberId == null ? "" : memberId.trim();
            hullId = hullId == null ? "" : hullId.trim();
        }

        /** A candidate without a hull id; the selection can still fall back to the member id. */
        public Candidate(String memberId, boolean flagship, boolean mothballed, boolean civilian) {
            this(memberId, "", flagship, mothballed, civilian);
        }
    }

    /**
     * The whole selection rule, as a pure function: {@code candidates} is the partner's mirror
     * roster in engine order, and the result is the member ids that should be spawned, in that same
     * order. A mothballed hull is never selected, and a civilian hull only in {@link Mode#ALL}.
     *
     * <p>{@link ShipScope#WHOLE_FLEET} returns every deployable id. {@link ShipScope#FLAGSHIP_ONLY}
     * returns exactly one: the hull matching {@code preferredMemberId} (the guest's own flagship,
     * when the reply could name it), else the first hull the engine flags as flagship, else the
     * first deployable ship. An empty list means this fleet has nothing to send.
     */
    public static java.util.List<String> selectForDeploy(java.util.List<Candidate> candidates,
                                                         Mode mode,
                                                         ShipScope scope,
                                                         String preferredMemberId) {
        if (candidates == null || candidates.isEmpty()) {
            return java.util.List.of();
        }
        Mode effectiveMode = mode == null ? Mode.COMBAT : mode;
        ShipScope effectiveScope = scope == null ? ShipScope.WHOLE_FLEET : scope;
        String preferred = preferredMemberId == null ? "" : preferredMemberId.trim();
        java.util.List<String> deployable = new java.util.ArrayList<>();
        Candidate preferredCandidate = null;
        Candidate firstFlagship = null;
        for (Candidate candidate : candidates) {
            if (candidate == null || !shouldDeploy(candidate.mothballed(), candidate.civilian(), effectiveMode)) {
                continue;
            }
            if (candidate.memberId().isEmpty()) {
                continue;
            }
            deployable.add(candidate.memberId());
            if (!preferred.isEmpty() && isPreferred(candidate, preferred)) {
                preferredCandidate = candidate;
            }
            if (firstFlagship == null && candidate.flagship()) {
                firstFlagship = candidate;
            }
        }
        if (effectiveScope == ShipScope.WHOLE_FLEET) {
            return java.util.List.copyOf(deployable);
        }
        if (deployable.isEmpty()) {
            return java.util.List.of();
        }
        Candidate chosen = preferredCandidate != null ? preferredCandidate : firstFlagship;
        String id = chosen != null ? chosen.memberId() : deployable.get(0);
        return java.util.List.of(id);
    }

    private static boolean isPreferred(Candidate candidate, String preferred) {
        return candidate.memberId().equals(preferred)
                || (!candidate.hullId().isEmpty() && candidate.hullId().equals(preferred));
    }

    /**
     * The count policy of a scope, independent of the roster: one ship, or the whole deployable
     * fleet (bounded where it is spawned by the caller's per-call cap). Exposed so the UI, the
     * host's ship-count line and the tests all read the same number.
     */
    public static int maxDeployCount(ShipScope scope) {
        return scope == ShipScope.FLAGSHIP_ONLY ? 1 : Integer.MAX_VALUE;
    }

    /** One real member as a {@link Candidate}, every flag read defensively. */
    public static Candidate candidateOf(FleetMemberAPI member) {
        if (member == null) {
            return new Candidate("", "", false, true, false);
        }
        return new Candidate(memberIdOf(member), hullIdOf(member), isFlagship(member),
                isMothballed(member), isCivilian(member));
    }

    /** {@link FleetMemberAPI#getHullId()} defensively; "" when the hull cannot name itself. */
    public static String hullIdOf(FleetMemberAPI member) {
        try {
            String hullId = member == null ? null : member.getHullId();
            return hullId == null ? "" : hullId.trim();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /** {@link FleetMemberAPI#isFlagship()} defensively: a member we cannot question is not one. */
    public static boolean isFlagship(FleetMemberAPI member) {
        if (member == null) {
            return false;
        }
        try {
            return member.isFlagship();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private static String memberIdOf(FleetMemberAPI member) {
        try {
            String id = member == null ? null : member.getId();
            return id == null ? "" : id.trim();
        } catch (RuntimeException | LinkageError ex) {
            return "";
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
