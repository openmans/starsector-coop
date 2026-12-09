package coop.fleet;

import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberStatusAPI;
import com.fs.starfarer.api.fleet.RepairTrackerAPI;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R13 live defect: the maintainer flew alone through hyperspace, pirates engaged the partner mirror,
 * and the fight resolved with no dialog, no arena and no decision — the pirates were gone and the
 * losses were applied to a fleet whose owner never chose anything.
 *
 * <p>The mechanism was a standing availability read as consent: the owner's {@code coop_ally} toggle
 * is not an answer to a particular engagement, but the ally-mirror surface treated it as one. The
 * rule pinned here is {@link coop.combat.CoopEngagementConsent}: while the owner has not decided
 * <em>this</em> fight, the tracker must not raise a join and must not read a result out of it, so
 * nothing is ever applied on the player's behalf. The fight is then held (fleets engaged, no result)
 * rather than simulated.
 *
 * <p>Self-contained fakes, because the tracker only ever sees a {@code CampaignFleetAPI} and a
 * {@code BattleAPI} — the same shape {@code CoopAllyBattleTrackerTest} drives.
 */
class CoopAllyBattleConsentTest {

    private static final String OWNER = "player-2";

    @Test
    void anEngagementTheOwnerNeverDecidedRaisesNoJoinAndIsNotFrozen() {
        FakeMirror mirror = new FakeMirror("a", "b", "c");
        mirror.battle = battleNamed("Pirate Raiders");
        // The standing toggle is on — the owner allows the mirror to fight *if asked*. That is not an
        // answer to this engagement, and the absence of a per-battle decision is the default.
        mirror.standingAllyToggle = true;

        CoopAllyBattleTracker tracker = new CoopAllyBattleTracker();
        tracker.poll(mirror.fleet(), OWNER, mirror.senderIds);

        assertNull(tracker.takeJoin(),
                "no fight may be announced to the owner for an engagement the owner never chose");
        assertFalse(tracker.frozen(),
                "nothing was consented, so the owner's snapshots must keep driving this fleet");
    }

    @Test
    void anEngagementTheOwnerIgnoresProducesNoResultWhenItEnds() {
        FakeMirror mirror = new FakeMirror("a", "b", "c");
        mirror.battle = battleNamed("Pirate Raiders");
        mirror.standingAllyToggle = true;
        CoopAllyBattleTracker tracker = new CoopAllyBattleTracker();
        tracker.poll(mirror.fleet(), OWNER, mirror.senderIds);

        // Vanilla let the fight happen anyway (the mirror is not isPlayerFleet()). The engine's
        // numbers are read here on the frame the battle ends.
        mirror.destroy("b");
        mirror.member("a").hullFraction = 0.3f;
        mirror.battle = null;
        tracker.poll(mirror.fleet(), OWNER, mirror.senderIds);

        assertNull(tracker.takeOutcome(),
                "a fight the owner never agreed to must not cost the owner a ship");
        assertFalse(tracker.frozen());
    }

    @Test
    void anExplicitDecisionStillSurfacesTheFightAndItsResult() {
        FakeMirror mirror = new FakeMirror("a", "b");
        mirror.battle = battleNamed("Hegemony Patrol");
        mirror.standingAllyToggle = true;
        mirror.engagementConsent = true;

        CoopAllyBattleTracker tracker = new CoopAllyBattleTracker();
        tracker.poll(mirror.fleet(), OWNER, mirror.senderIds);

        assertNotNull(tracker.takeJoin(), "a consented join is mirrored exactly as before");
        assertTrue(tracker.frozen());

        mirror.destroy("b");
        mirror.battle = null;
        tracker.poll(mirror.fleet(), OWNER, mirror.senderIds);

        coop.combat.CoopAllyBattleOutcome outcome = tracker.takeOutcome();
        assertNotNull(outcome, "a consented fight's losses still reach the owner");
        assertEquals(List.of("owner-b"), outcome.destroyedMemberIds());
    }

    @Test
    void aStandingToggleAloneIsNotConsent() {
        FakeMirror mirror = new FakeMirror("a");
        mirror.battle = battleNamed("Pirate Raiders");
        mirror.standingAllyToggle = true;
        mirror.engagementConsent = false;

        CoopAllyBattleTracker tracker = new CoopAllyBattleTracker();
        tracker.poll(mirror.fleet(), OWNER, mirror.senderIds);

        assertNull(tracker.takeJoin());
    }

    @Test
    void aMirrorThatCannotAnswerForItsConsentIsHeldRatherThanSimulated() {
        // The conservative reading: an unreadable memory is not a yes.
        FakeMirror mirror = new FakeMirror("a");
        mirror.battle = battleNamed("Pirate Raiders");
        mirror.memoryThrows = true;

        CoopAllyBattleTracker tracker = new CoopAllyBattleTracker();
        tracker.poll(mirror.fleet(), OWNER, mirror.senderIds);

        assertNull(tracker.takeJoin());
        assertFalse(tracker.frozen());
    }

    private static void assertEquals(List<String> expected, List<String> actual) {
        org.junit.jupiter.api.Assertions.assertEquals(expected, actual, "owner-side ids");
    }

    // ---- fakes -----------------------------------------------------------------------------------

    private static final class FakeMember {
        final String engineId;
        float hullFraction = 1f;
        float cr = 1f;

        FakeMember(String engineId) {
            this.engineId = engineId;
        }

        FleetMemberAPI proxy() {
            FleetMemberStatusAPI status = (FleetMemberStatusAPI) Proxy.newProxyInstance(
                    FleetMemberStatusAPI.class.getClassLoader(),
                    new Class<?>[] {FleetMemberStatusAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getHullFraction" -> hullFraction;
                        case "toString" -> "Status";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
            RepairTrackerAPI repair = (RepairTrackerAPI) Proxy.newProxyInstance(
                    RepairTrackerAPI.class.getClassLoader(),
                    new Class<?>[] {RepairTrackerAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getCR" -> cr;
                        case "toString" -> "Repair";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
            return (FleetMemberAPI) Proxy.newProxyInstance(
                    FleetMemberAPI.class.getClassLoader(),
                    new Class<?>[] {FleetMemberAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getId" -> engineId;
                        case "isFighterWing" -> false;
                        case "getStatus" -> status;
                        case "getRepairTracker" -> repair;
                        case "toString" -> "Member " + engineId;
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
        }
    }

    /** A partner mirror whose roster, battle, posture and per-battle decision a test can move. */
    private static final class FakeMirror {
        final List<FakeMember> members = new ArrayList<>();
        final Map<String, String> senderIds = new LinkedHashMap<>();
        BattleAPI battle;
        boolean standingAllyToggle;
        boolean engagementConsent;
        boolean memoryThrows;

        FakeMirror(String... engineIds) {
            for (String engineId : engineIds) {
                members.add(new FakeMember(engineId));
                senderIds.put(engineId, "owner-" + engineId);
            }
        }

        FakeMember member(String engineId) {
            for (FakeMember member : members) {
                if (member.engineId.equals(engineId)) {
                    return member;
                }
            }
            throw new IllegalArgumentException(engineId);
        }

        void destroy(String engineId) {
            members.removeIf(member -> member.engineId.equals(engineId));
        }

        MemoryAPI memory() {
            return (MemoryAPI) Proxy.newProxyInstance(
                    MemoryAPI.class.getClassLoader(), new Class<?>[] {MemoryAPI.class},
                    (proxy, method, args) -> {
                        if (memoryThrows) {
                            throw new IllegalStateException("memory unavailable");
                        }
                        return switch (method.getName()) {
                            case "getBoolean" -> flag(args == null ? null : (String) args[0]);
                            case "get" -> flag(args == null ? null : (String) args[0]) ? Boolean.TRUE : null;
                            case "contains" -> flag(args == null ? null : (String) args[0]);
                            case "toString" -> "Memory";
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == args[0];
                            default -> defaultValue(method.getReturnType());
                        };
                    });
        }

        private boolean flag(String key) {
            if (CoopMirrorTags.ENGAGEMENT_CONSENT_FLAG.equals(key)) {
                return engagementConsent;
            }
            if (CoopMirrorTags.ALLY_ALLOWED_FLAG.equals(key)) {
                return standingAllyToggle;
            }
            return false;
        }

        CampaignFleetAPI fleet() {
            FleetDataAPI data = (FleetDataAPI) Proxy.newProxyInstance(
                    FleetDataAPI.class.getClassLoader(), new Class<?>[] {FleetDataAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getMembersListCopy" -> {
                            List<FleetMemberAPI> copy = new ArrayList<>();
                            for (FakeMember member : members) {
                                copy.add(member.proxy());
                            }
                            yield copy;
                        }
                        case "toString" -> "FleetData";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
            return (CampaignFleetAPI) Proxy.newProxyInstance(
                    CampaignFleetAPI.class.getClassLoader(), new Class<?>[] {CampaignFleetAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getBattle" -> battle;
                        case "getFleetData" -> data;
                        case "getMemoryWithoutUpdate" -> memoryThrows
                                ? throwMemory() : memory();
                        case "getName" -> "partner Ayo";
                        case "toString" -> "Mirror";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
        }

        private static MemoryAPI throwMemory() {
            throw new IllegalStateException("memory unavailable");
        }
    }

    /** A battle whose other side has one primary fleet with the given name. */
    private static BattleAPI battleNamed(String enemyName) {
        CampaignFleetAPI enemy = (CampaignFleetAPI) Proxy.newProxyInstance(
                CampaignFleetAPI.class.getClassLoader(), new Class<?>[] {CampaignFleetAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> enemyName;
                    case "toString" -> "Enemy";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        List<CampaignFleetAPI> otherSide = List.of(enemy);
        return (BattleAPI) Proxy.newProxyInstance(
                BattleAPI.class.getClassLoader(), new Class<?>[] {BattleAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getOtherSideFor" -> otherSide;
                    case "getPrimary" -> enemy;
                    case "toString" -> "Battle " + enemyName;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }
}
