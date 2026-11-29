package coop.campaign;

import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.characters.AbilityPlugin;
import coop.fleet.CoopGuestMirrorHandle;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The one decision the host makes for a guest's world-affecting ability, extracted as a pure static
 * so it can be exercised without an engine: which ability gets run on the guest mirror. Reputation is
 * deliberately not one of this class's concerns any more -- the guest's own vanilla pulse charges it.
 */
class CoopAbilityEffectApplierTest {

    // ---- Routing -------------------------------------------------------------------------------

    @Test
    void interdictionAndDistressCallRunOnTheMirror() {
        assertEquals(CoopAbilityEffectApplier.Decision.ACTIVATE_ON_MIRROR,
                CoopAbilityEffectApplier.decide("interdiction_pulse", true));
        assertEquals(CoopAbilityEffectApplier.Decision.ACTIVATE_ON_MIRROR,
                CoopAbilityEffectApplier.decide("distress_call", true));
    }

    @Test
    void noMirrorMeansNothingToActivateOn() {
        assertEquals(CoopAbilityEffectApplier.Decision.SKIP_NO_MIRROR,
                CoopAbilityEffectApplier.decide("interdiction_pulse", false));
        assertEquals(CoopAbilityEffectApplier.Decision.SKIP_NO_MIRROR,
                CoopAbilityEffectApplier.decide("distress_call", false));
    }

    /** Activating it would fight CoopSensorSync's per-frame pin, so it is a no-op either way. */
    @Test
    void sensorBurstIsAlreadyReplicatedWithOrWithoutAMirror() {
        assertEquals(CoopAbilityEffectApplier.Decision.SKIP_ALREADY_REPLICATED,
                CoopAbilityEffectApplier.decide("sensor_burst", true));
        assertEquals(CoopAbilityEffectApplier.Decision.SKIP_ALREADY_REPLICATED,
                CoopAbilityEffectApplier.decide("sensor_burst", false));
    }

    @Test
    void abilitiesWithNoHostSideEffectAreReportedAsUnhandled() {
        assertEquals(CoopAbilityEffectApplier.Decision.SKIP_UNHANDLED,
                CoopAbilityEffectApplier.decide("remote_survey", true));
        assertEquals(CoopAbilityEffectApplier.Decision.SKIP_UNHANDLED,
                CoopAbilityEffectApplier.decide("some_mod_ability", true));
    }

    /**
     * Task R3b: the guest's Generate Slipsurge runs on the guest's mirror so the host's world gets
     * the terrain. The ability is a duration plugin, so the terrain only appears when the mirror's
     * countdown reaches 1 — but the host has to start that countdown, which is what this routing does.
     */
    @Test
    void generateSlipsurgeRunsOnTheMirror() {
        assertEquals(CoopAbilityEffectApplier.Decision.ACTIVATE_ON_MIRROR,
                CoopAbilityEffectApplier.decide("generate_slipsurge", true));
        assertEquals(CoopAbilityEffectApplier.Decision.SKIP_NO_MIRROR,
                CoopAbilityEffectApplier.decide("generate_slipsurge", false));
    }

    /** The engine seam: a published mirror fleet gets the vanilla plugin added and activated. */
    @Test
    void applyActivatesTheSlipsurgePluginOnThePublishedMirror() {
        java.util.Set<String> known = new java.util.HashSet<>();
        boolean[] activated = {false};
        AbilityPlugin plugin = (AbilityPlugin) java.lang.reflect.Proxy.newProxyInstance(
                AbilityPlugin.class.getClassLoader(), new Class<?>[]{AbilityPlugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isUsable" -> true;
                    case "activate" -> {
                        activated[0] = true;
                        yield null;
                    }
                    case "toString" -> "FakeSlipsurge";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        CampaignFleetAPI mirror = (CampaignFleetAPI) java.lang.reflect.Proxy.newProxyInstance(
                CampaignFleetAPI.class.getClassLoader(), new Class<?>[]{CampaignFleetAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isAlive" -> true;
                    case "getContainingLocation" -> java.lang.reflect.Proxy.newProxyInstance(
                            com.fs.starfarer.api.campaign.LocationAPI.class.getClassLoader(),
                            new Class<?>[]{com.fs.starfarer.api.campaign.LocationAPI.class},
                            (location, locationMethod, locationArgs) -> null);
                    case "hasAbility" -> known.contains((String) args[0]);
                    case "addAbility" -> {
                        known.add((String) args[0]);
                        yield null;
                    }
                    case "getAbility" -> plugin;
                    case "toString" -> "FakeMirror";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        CoopGuestMirrorHandle.publishForPlayer("guest-player", mirror);
        try {
            assertEquals(CoopAbilityEffectApplier.Decision.ACTIVATE_ON_MIRROR,
                    CoopAbilityEffectApplier.apply("generate_slipsurge", "guest-player"));
            assertTrue(activated[0], "the vanilla plugin must run on the guest's mirror");
            assertEquals(java.util.Set.of("generate_slipsurge"), known);
        } finally {
            CoopGuestMirrorHandle.clear();
        }
    }

    @Test
    void blankAndNullIdsAreUnhandledRatherThanThrowing() {
        assertEquals(CoopAbilityEffectApplier.Decision.SKIP_UNHANDLED,
                CoopAbilityEffectApplier.decide(null, true));
        assertEquals(CoopAbilityEffectApplier.Decision.SKIP_UNHANDLED,
                CoopAbilityEffectApplier.decide("   ", true));
    }

    @Test
    void idsAreTrimmed() {
        assertEquals(CoopAbilityEffectApplier.Decision.ACTIVATE_ON_MIRROR,
                CoopAbilityEffectApplier.decide("  interdiction_pulse  ", true));
    }

    // ---- No reputation hit ---------------------------------------------------------------------

    /**
     * The guest's own vanilla pulse already charges {@code INTERDICTED} locally (its fleet <em>is</em>
     * the player fleet there) and {@code onPlayerReputationChange} forwards that to the host as a
     * {@code GUEST_REP_DELTA}. The host-side manual hit that used to live here made the canonical
     * standing move twice per victim, so it is gone -- and must stay gone.
     */
    @Test
    void theHostAppliesNoReputationHitOfItsOwnForAGuestPulse() {
        for (java.lang.reflect.Method method
                : CoopAbilityEffectApplier.class.getDeclaredMethods()) {
            String name = method.getName().toLowerCase(java.util.Locale.ROOT);
            assertFalse(name.contains("rep"),
                    "reputation is charged by the guest's own vanilla pulse, not here: " + name);
        }
    }
}
