package coop.combat.live;

import coop.config.CoopOptionsRegistry;
import coop.config.CoopOptionsStore;
import coop.ui.CoopUiLang;
import coop.util.CoopLog;

import com.fs.starfarer.api.Global;

/**
 * R7.0: the fuse between the co-op live-piloting arena and the "3D Sector" mod
 * ({@code starsector3d}).
 *
 * <p><b>The problem.</b> 3D Sector replaces the battle simulation: the engine's own
 * {@code ShipAPI} objects are frozen there while the mod draws its own {@code Ship3D}. The co-op
 * live arena streams vanilla ships, seats, inputs and projectiles, so in a 3D battle it has nothing
 * it can actually drive - it does not fly the player's ship, it breaks the arena.
 *
 * <p><b>The fuse.</b> Detect the mod by id through {@code ModManagerAPI.isModEnabled}, with no
 * reflection and no reference to any of its classes, and decide once per battle:
 * <ul>
 *   <li>{@link Decision#NO_3D} - the mod is not loaded. Everything behaves exactly as before; this
 *       class is a no-op.</li>
 *   <li>{@link Decision#LIVE_PILOTING_BLOCKED} - the mod is loaded and
 *       {@code coop.integration.starsector3d} is off (the shipped default). Live piloting is not
 *       started for this battle: no {@code COMBAT_INIT}, no puppet arena, no seats. The feed says
 *       why ({@link #blockedFeedLine()}) and the co-op campaign keeps running - which is the whole
 *       point of a fuse rather than a crash.</li>
 *   <li>{@link Decision#LIVE_PILOTING_UNSUPPORTED} - the mod is loaded and the option was turned on
 *       deliberately. The pre-R7 behaviour is kept (the arena is attempted), and the log carries an
 *       honest WARN that live piloting in 3D is not supported until R7.A/R7.B land.</li>
 * </ul>
 *
 * <p>Both players run the same build and the same mod set (the handshake refuses mismatches), so
 * the fuse normally answers the same way on both sides. The client-side check exists anyway: it is
 * what keeps a guest whose own install has the 3D mod out of an arena it could not use, even when
 * the authority is an older build that never asked.
 *
 * <p>The decision itself is a pure function of two booleans, so the whole table is a unit test with
 * no game running. The engine reads are deliberately thin and wrapped: a mod manager that cannot
 * be reached must fall back to "no 3D" (today's behaviour) rather than take a battle down.
 */
public final class CoopStarsector3DGuard {

    /** The 3D Sector mod's id, exactly as it appears in its {@code mod_info.json}. */
    public static final String MOD_ID = "starsector3d";

    /** The player-facing switch; see {@link CoopOptionsRegistry#STARSECTOR_3D}. */
    public static final String OPTION_KEY = CoopOptionsRegistry.STARSECTOR_3D;

    /** The feed line in English. */
    public static final String BLOCKED_LINE_EN =
            "3D battle: live piloting is unavailable (turn on \"3D mode\" in Coop Options)";

    /** The feed line in Russian - the shipped default language. */
    public static final String BLOCKED_LINE_RU =
            "3D-бой: живое пилотирование недоступно (включите «Режим 3D» в Coop Options)";

    /**
     * The answer for one battle. {@link #blocksLivePiloting()} is the only question the handlers
     * ask; the other two states exist so the log can tell "no 3D" apart from "3D, opted in".
     */
    public enum Decision {
        /** The 3D Sector mod is not loaded: live piloting as usual. */
        NO_3D,
        /** 3D is loaded and the option is off: this battle gets no live piloting. */
        LIVE_PILOTING_BLOCKED,
        /** 3D is loaded and the option is on: live piloting is attempted, and logged unsupported. */
        LIVE_PILOTING_UNSUPPORTED;

        /** True when live piloting must not start for this battle. */
        public boolean blocksLivePiloting() {
            return this == LIVE_PILOTING_BLOCKED;
        }

        /** True when the battle is being run by the 3D Sector mod at all. */
        public boolean threeDBattle() {
            return this != NO_3D;
        }
    }

    /** Test-only override of {@link #decision()}; {@code null} means "ask the engine". */
    private static volatile Decision forcedDecisionForTests;

    private CoopStarsector3DGuard() {
    }

    /**
     * Forces the live answer for a test. The fuse's real inputs are the engine's mod list and the
     * player's settings file, neither of which a unit test can install; the pure
     * {@link #decide(boolean, boolean)} covers the table, and this seam lets a handler test state
     * "this battle is a blocked 3D one" without either. Nothing in the mod calls it.
     */
    public static void forceDecisionForTests(Decision decision) {
        forcedDecisionForTests = decision;
    }

    /** Drops {@link #forceDecisionForTests(Decision)}. Tests only. */
    public static void clearForcedDecisionForTests() {
        forcedDecisionForTests = null;
    }

    /**
     * The whole fuse, as a pure function.
     *
     * @param threeDEnabled whether {@code starsector3d} is an enabled mod
     * @param optionEnabled whether {@code coop.integration.starsector3d} is on
     */
    public static Decision decide(boolean threeDEnabled, boolean optionEnabled) {
        if (!threeDEnabled) {
            return Decision.NO_3D;
        }
        return optionEnabled ? Decision.LIVE_PILOTING_UNSUPPORTED : Decision.LIVE_PILOTING_BLOCKED;
    }

    /**
     * Whether the 3D Sector mod is enabled in this install. Any failure - no settings, no mod
     * manager, a mod list that throws - answers {@code false}, i.e. today's behaviour: a detection
     * that cannot run must not disable a battle.
     */
    public static boolean isThreeDEnabled() {
        try {
            if (Global.getSettings() == null || Global.getSettings().getModManager() == null) {
                return false;
            }
            return Global.getSettings().getModManager().isModEnabled(MOD_ID);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopStarsector3DGuard.class,
                    "Could not read the mod list while checking for " + MOD_ID
                            + "; assuming no 3D battle", ex);
            return false;
        }
    }

    /**
     * Whether {@code coop.integration.starsector3d} is on. Read through the normal option stack
     * (command line, user file, shipped default), so the launcher switch and the in-game page are
     * the same value. An unreadable option is the shipped default: off.
     */
    public static boolean optionEnabled() {
        try {
            CoopOptionsRegistry.Option option = CoopOptionsRegistry.require(OPTION_KEY);
            String raw = CoopOptionsStore.system().string(OPTION_KEY);
            return Boolean.parseBoolean(option.coerce(raw).value());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopStarsector3DGuard.class,
                    "Could not read " + OPTION_KEY + "; treating 3D mode as off", ex);
            return false;
        }
    }

    /** The live decision for this install at this moment. */
    public static Decision decision() {
        Decision forced = forcedDecisionForTests;
        return forced == null ? decide(isThreeDEnabled(), optionEnabled()) : forced;
    }

    /** The line the feed gets when live piloting is skipped because this is a 3D battle. */
    public static String blockedFeedLine() {
        return CoopUiLang.tr(BLOCKED_LINE_EN, BLOCKED_LINE_RU);
    }

    /**
     * The one-clause reason that travels in an {@code ALLY_JOIN_RESULT}'s detail field. English and
     * ASCII-only on purpose: it is a wire string, and the receiving side prints its own localized
     * sentence for the outcome itself.
     */
    public static String blockedDetail() {
        return "3D battle: live piloting is unavailable (3D mode is off in Coop Options)";
    }

    /**
     * Writes the honest log line for a battle that the fuse saw. Called once at the gate that would
     * have started live piloting; {@link Decision#NO_3D} stays silent because it is the normal case.
     *
     * @param decision the answer from {@link #decision()}
     * @param where    the call site, for the log ("COMBAT_INIT", "ally join", "mid-battle join")
     * @param battleId the battle's id when one is known, otherwise {@code ""}
     */
    public static void logDecision(Decision decision, String where, String battleId) {
        if (decision == null || decision == Decision.NO_3D) {
            return;
        }
        String battle = battleId == null || battleId.isBlank() ? "" : " battle=" + battleId;
        if (decision.blocksLivePiloting()) {
            CoopLog.warn(CoopStarsector3DGuard.class,
                    "Coop live combat: " + MOD_ID + " is enabled and " + OPTION_KEY
                            + "=false - live piloting is NOT started (" + where + ")" + battle
                            + "; the co-op campaign keeps running");
        } else {
            CoopLog.warn(CoopStarsector3DGuard.class,
                    "Coop live combat: " + MOD_ID + " is enabled and " + OPTION_KEY
                            + "=true - live piloting in a 3D battle is NOT supported yet"
                            + " (R7.A/R7.B), the arena may misbehave (" + where + ")" + battle);
        }
    }
}
