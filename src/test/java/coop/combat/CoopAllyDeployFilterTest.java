package coop.combat;

import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.config.CoopOptionsRegistry;
import coop.testing.ProxyDefaults;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.Map;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ally-deploy rule: which of a partner's mirrored hulls fly into someone else's battle.
 *
 * <p>Everything here is the pure truth table plus the two defensive readers, so the whole class runs
 * without an engine, a sector or a settings file. What it pins is the ship the players see: a
 * freighter or tanker stays in the campaign by default, and only an explicit
 * {@code coop.allyDeployShips=all} sends it in.
 */
class CoopAllyDeployFilterTest {

    // ---- the decision ---------------------------------------------------------------------------

    @Test
    void combatModeDeploysWarshipsAndLeavesCiviliansAtHome() {
        assertTrue(CoopAllyDeployFilter.shouldDeploy(false, false,
                CoopAllyDeployFilter.Mode.COMBAT), "a warship deploys");
        assertFalse(CoopAllyDeployFilter.shouldDeploy(false, true,
                CoopAllyDeployFilter.Mode.COMBAT), "a freighter or tanker stays in the campaign");
    }

    @Test
    void allModeRestoresTheOldWholeFleetBehaviour() {
        assertTrue(CoopAllyDeployFilter.shouldDeploy(false, false,
                CoopAllyDeployFilter.Mode.ALL));
        assertTrue(CoopAllyDeployFilter.shouldDeploy(false, true,
                CoopAllyDeployFilter.Mode.ALL),
                "all is what the deploy path did before the option existed");
    }

    @Test
    void aMothballedHullNeverDeploysInEitherMode() {
        for (CoopAllyDeployFilter.Mode mode : CoopAllyDeployFilter.Mode.values()) {
            assertFalse(CoopAllyDeployFilter.shouldDeploy(true, false, mode),
                    mode + ": a mothballed warship is not in service");
            assertFalse(CoopAllyDeployFilter.shouldDeploy(true, true, mode),
                    mode + ": a mothballed civilian hull is doubly out");
        }
    }

    @Test
    void onlyAllKeepsCivilianHullsOutOfTheCampaign() {
        assertTrue(CoopAllyDeployFilter.keepsCivilianHulls(CoopAllyDeployFilter.Mode.COMBAT));
        assertFalse(CoopAllyDeployFilter.keepsCivilianHulls(CoopAllyDeployFilter.Mode.ALL));
    }

    // ---- the option value -----------------------------------------------------------------------

    @Test
    void theModeIsParsedCaseInsensitivelyAndFallsBackToCombat() {
        assertEquals(CoopAllyDeployFilter.Mode.ALL, CoopAllyDeployFilter.Mode.of("all"));
        assertEquals(CoopAllyDeployFilter.Mode.ALL, CoopAllyDeployFilter.Mode.of(" ALL "));
        assertEquals(CoopAllyDeployFilter.Mode.COMBAT, CoopAllyDeployFilter.Mode.of("combat"));
        assertEquals(CoopAllyDeployFilter.Mode.COMBAT, CoopAllyDeployFilter.Mode.of("Combat"));

        assertEquals(CoopAllyDeployFilter.Mode.COMBAT, CoopAllyDeployFilter.Mode.of(null),
                "no value is the default, not a crash");
        assertEquals(CoopAllyDeployFilter.Mode.COMBAT, CoopAllyDeployFilter.Mode.of(""),
                "a blank setting reads as unset");
        assertEquals(CoopAllyDeployFilter.Mode.COMBAT, CoopAllyDeployFilter.Mode.of("everything"),
                "a typo leaves the freighter at home rather than throwing it into a fight");
    }

    @Test
    void theOptionValuesAreTheOnesTheRegistryShips() {
        CoopOptionsRegistry.Option option =
                CoopOptionsRegistry.require(CoopOptionsRegistry.ALLY_DEPLOY_SHIPS);

        assertEquals(CoopOptionsRegistry.Tier.CLIENT, option.tier(),
                "the choice is local: nothing about it is sent to the partner");
        assertEquals(CoopOptionsRegistry.Type.ENUM, option.type());
        assertEquals("combat", option.defaultValue(), "combat-only is the shipped default");
        assertEquals(java.util.List.of("combat", "all"), option.allowedValues());
        assertEquals(CoopAllyDeployFilter.OPTION_KEY, option.key(),
                "the filter names the registered key, not a private string literal");
        for (CoopAllyDeployFilter.Mode mode : CoopAllyDeployFilter.Mode.values()) {
            assertEquals(mode, CoopAllyDeployFilter.Mode.of(mode.optionValue()),
                    mode + " must survive a round trip through its stored value");
            assertTrue(option.allowedValues().contains(mode.optionValue()),
                    mode + "'s value is not an allowed value of the option");
        }
    }

    /**
     * Headless - no {@code Global.getSettings()}, no settings file - the store resolves the key to
     * its registry default. That is the state every unit test and every early-game read sees, and it
     * has to be the safe one.
     */
    @Test
    void withoutASettingsFileTheModeIsTheShippedDefault() {
        assertEquals(CoopAllyDeployFilter.Mode.COMBAT, CoopAllyDeployFilter.configuredMode());
    }

    // ---- the defensive readers ------------------------------------------------------------------

    @Test
    void membersAreReadThroughTheirOwnFlags() {
        CoopAllyDeployFilter.Mode combat = CoopAllyDeployFilter.Mode.COMBAT;
        CoopAllyDeployFilter.Mode all = CoopAllyDeployFilter.Mode.ALL;

        assertTrue(CoopAllyDeployFilter.shouldDeploy(member(false, false), combat));
        assertFalse(CoopAllyDeployFilter.shouldDeploy(member(true, false), combat));
        assertFalse(CoopAllyDeployFilter.shouldDeploy(member(false, true), combat));
        assertTrue(CoopAllyDeployFilter.shouldDeploy(member(false, true), all));
        assertTrue(CoopAllyDeployFilter.shouldDeploy(member(false, false), all));
    }

    @Test
    void aMemberThatCannotAnswerIsNotCivilianSoItStillDeploys() {
        FleetMemberAPI broken = brokenMember("isCivilian");
        assertFalse(CoopAllyDeployFilter.isCivilian(broken),
                "an unreadable civilian flag reads as a warship: a missing warship is the worse bug");
        assertTrue(CoopAllyDeployFilter.shouldDeploy(broken, CoopAllyDeployFilter.Mode.COMBAT));
    }

    @Test
    void aMemberThatCannotSayItIsMothballedCountsAsMothballed() {
        FleetMemberAPI broken = brokenMember("isMothballed");
        assertTrue(CoopAllyDeployFilter.isMothballed(broken));
        assertFalse(CoopAllyDeployFilter.shouldDeploy(broken, CoopAllyDeployFilter.Mode.ALL),
                "not spawning a hull the engine cannot vouch for is the pre-existing rule");
    }

    @Test
    void aNullMemberIsNeverDeployed() {
        for (CoopAllyDeployFilter.Mode mode : CoopAllyDeployFilter.Mode.values()) {
            assertFalse(CoopAllyDeployFilter.shouldDeploy((FleetMemberAPI) null, mode));
        }
        assertFalse(CoopAllyDeployFilter.isCivilian(null));
        assertTrue(CoopAllyDeployFilter.isMothballed(null));
        assertNotNull(CoopAllyDeployFilter.Mode.COMBAT);
    }

    // ---- fixtures -------------------------------------------------------------------------------

    private static FleetMemberAPI member(boolean mothballed, boolean civilian) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("isMothballed", mothballed);
        values.put("isCivilian", civilian);
        return (FleetMemberAPI) Proxy.newProxyInstance(
                CoopAllyDeployFilterTest.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isMothballed" -> values.get("isMothballed");
                    case "isCivilian" -> values.get("isCivilian");
                    case "toString" -> "member";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    /** A member whose one named flag throws, the way a partially-torn-down hull would. */
    private static FleetMemberAPI brokenMember(String failingMethod) {
        return (FleetMemberAPI) Proxy.newProxyInstance(
                CoopAllyDeployFilterTest.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> {
                    if (method.getName().equals(failingMethod)) {
                        throw new IllegalStateException("not while the battle is tearing down");
                    }
                    return switch (method.getName()) {
                        case "toString" -> "broken-member";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> ProxyDefaults.defaultValue(method.getReturnType());
                    };
                });
    }
}
