package coop.combat;

import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import coop.ui.CoopTitleScreenOverlay;
import coop.util.CoopLog;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;

/**
 * The only mod code that runs while a client is inside a battle (Phase 14).
 *
 * <p>Registered through the mod's {@code data/config/settings.json} {@code "plugins"} map, which is
 * vanilla's documented surface for it ("add EveryFrameCombatPlugins here (with unique keys)",
 * core {@code settings.json}) and the same merge the mod already relies on for
 * {@code newGameSectorProcGen}. The engine instantiates it and adds it to <em>every</em> combat
 * engine, including the refit simulator, missions, and the title-screen sim — so this class carries
 * no gate of its own beyond "is there a bridge"; {@link CoopBattleBridge#onCombatFrame} does the
 * campaign-battle and session checks.
 *
 * <p>It is deliberately a dumb forwarder. All state lives in {@link CoopBattleBridge}, which the
 * campaign pump owns, because this object's lifetime is one battle while the battle's coop identity
 * has to outlive it.
 *
 * <p>Never throws: an exception escaping a combat-plugin frame would take the player's battle down.
 */
public class CoopBattleStatusCombatPlugin extends BaseEveryFrameCombatPlugin {

    private CombatEngineAPI engine;
    /** When to ask for the deployment screen again while the arena is still arming. */
    private static final long SUPPRESSION_RETRY_MILLIS = 500L;
    private static final long SUPPRESSION_WINDOW_MILLIS = 10_000L;
    private long lastSuppressionAtMillis;
    private final long suppressionWindowStartMillis = System.currentTimeMillis();

    @Override
    public void init(CombatEngineAPI engine) {
        this.engine = engine;
        // The live-combat puppet arena starts from two synthetic fleets whose only member is a marker
        // frigate. Vanilla would open the deployment dialog for them - one small ship, zero command
        // points, nothing to deploy - and the streamed battle never gets a chance to appear until the
        // player confirms a screen that has no meaning here. CombatState skips the dialog when the
        // engine says so, and this is the only hook that runs before that decision.
        if (shouldSuppressDeploymentDialog(engine, bridgeArenaActive())) {
            suppressDeploymentDialog(engine);
        }
    }

    /** The bridge's answer, isolated so a null bridge (solo battle, no pump) reads as "no". */
    private static boolean bridgeArenaActive() {
        try {
            CoopBattleBridge bridge = CoopBattleBridge.active();
            // R5: a training duel also opens without a deployment screen - both fleets are one hull
            // each and there is nothing to choose.
            return bridge != null && (bridge.clientArenaActive() || bridge.isTrainingBattle());
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** True only for the puppet arena; a normal battle keeps its deployment screen. */
    static boolean shouldSuppressDeploymentDialog(CombatEngineAPI engine, boolean arenaActive) {
        return engine != null && arenaActive;
    }

    /**
     * The setter lives on the engine implementation, not on the API interface, so it is reached with
     * a {@link MethodHandle}: this class is loaded by the scripts class loader, which refuses
     * {@code java.lang.reflect} outright ("File access and reflection are not allowed to scripts"),
     * and the reflection version of this method threw exactly that on every live arena - the
     * deployment screen stayed up over the streamed battle.
     */
    private static volatile MethodHandle deploymentSetter;
    private static volatile boolean deploymentSetterResolved;
    private static volatile boolean suppressionLogged;

    private static void suppressDeploymentDialog(CombatEngineAPI engine) {
        try {
            MethodHandle setter = deploymentSetter(engine.getClass());
            if (setter == null) {
                CoopLog.warn(CoopBattleStatusCombatPlugin.class,
                        "Coop could not suppress the puppet arena's deployment dialog:"
                                + " setShowDeploymentDialog is not reachable on " + engine.getClass().getName());
                return;
            }
            setter.invoke(engine, false);
            if (!suppressionLogged) {
                suppressionLogged = true;
                CoopLog.info(CoopBattleStatusCombatPlugin.class,
                        "Coop puppet arena: deployment dialog suppressed; the streamed battle is the fleet");
            }
        } catch (Throwable ex) {
            // MethodHandle.invoke declares Throwable; nothing may escape a combat plugin's init.
            CoopLog.warn(CoopBattleStatusCombatPlugin.class,
                    "Coop could not suppress the puppet arena's deployment dialog", ex);
        }
    }

    /** Resolves {@code setShowDeploymentDialog(boolean)} once per engine class, without reflection. */
    private static MethodHandle deploymentSetter(Class<?> engineClass) {
        MethodHandle cached = deploymentSetter;
        if (cached != null) {
            return cached;
        }
        if (deploymentSetterResolved) {
            return null;
        }
        synchronized (CoopBattleStatusCombatPlugin.class) {
            if (deploymentSetter != null) {
                return deploymentSetter;
            }
            if (deploymentSetterResolved) {
                return null;
            }
            try {
                deploymentSetter = MethodHandles.publicLookup().findVirtual(engineClass,
                        "setShowDeploymentDialog", MethodType.methodType(void.class, boolean.class));
                return deploymentSetter;
            } catch (NoSuchMethodException | IllegalAccessException | RuntimeException | LinkageError ex) {
                deploymentSetterResolved = true;
                CoopLog.warn(CoopBattleStatusCombatPlugin.class,
                        "Coop could not resolve setShowDeploymentDialog on " + engineClass.getName(), ex);
                return null;
            }
        }
    }

    /**
     * Vanilla's core controls run after this hook, and {@code CombatState} turns the pilot hull's
     * right mouse button into {@code TOGGLE_SHIELD_OR_PHASE_CLOAK}. In a puppet arena that hull is
     * the engine's player ship, so the same press would flip the local shield <em>and</em> be read
     * by the capture — two inversions, one click, and the authority was told "down" every time the
     * player asked for "up". This pass lets the live client claim the press first. Only the RMB is
     * consumed; the same pass also <em>reads</em> the weapon-group keys unconsumed, because vanilla
     * consumes those on the hull before the frame's event list reaches the client (and the hull's
     * own state, not the event, is what the capture prefers anyway).
     */
    @Override
    public void processInputPreCoreControls(float amount, List<InputEventAPI> events) {
        try {
            CoopBattleBridge bridge = CoopBattleBridge.active();
            if (bridge != null) {
                bridge.preCoreInput(events);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleStatusCombatPlugin.class, "Coop pre-core input failed", ex);
        }
    }

    /**
     * R5: the PvP result screen. Drawn here because this plugin is the only mod hook that runs on
     * every combat frame and the arena has no dialog to show a verdict in. The bridge owns what is
     * drawn; this method owns only the fact that the UI pass happened.
     */
    @Override
    public void renderInUICoords(com.fs.starfarer.api.combat.ViewportAPI viewport) {
        try {
            CoopBattleBridge bridge = CoopBattleBridge.active();
            if (bridge != null) {
                bridge.renderPvpOverlay(viewport);
                bridge.renderSandboxOverlay(viewport);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleStatusCombatPlugin.class, "Coop PvP result render failed", ex);
        }
    }

    @Override
    public void advance(float amount, List<InputEventAPI> events) {
        try {
            if (Global.getCurrentState() == GameState.TITLE) {
                CoopTitleScreenOverlay.onTitleFrame();
            }
            CoopBattleBridge bridge = CoopBattleBridge.active();
            if (bridge == null) {
                return;
            }
            CombatEngineAPI target = engine != null ? engine : Global.getCombatEngine();
            if (target == null) {
                return;
            }
            // init() runs once, before the arena's fleets exist; if that attempt did not stick, keep
            // asking for the first few seconds. The setter is idempotent and costs a handle invoke.
            if (bridge.clientArenaActive()) {
                long now = System.currentTimeMillis();
                if (now - lastSuppressionAtMillis >= SUPPRESSION_RETRY_MILLIS
                        && now - suppressionWindowStartMillis <= SUPPRESSION_WINDOW_MILLIS) {
                    lastSuppressionAtMillis = now;
                    suppressDeploymentDialog(target);
                }
            }
            bridge.onCombatFrame(target, amount, events, System.currentTimeMillis());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleStatusCombatPlugin.class, "Coop combat status frame failed", ex);
        }
    }
}
