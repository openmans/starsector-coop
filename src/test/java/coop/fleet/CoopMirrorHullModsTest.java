package coop.fleet;

import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import coop.testing.ProxyDefaults;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R6.2: ordinary (non-permanent) hullmods ride the roster and land on the mirrored ship.
 *
 * <p>Before this, only the three <em>permanent</em> lists travelled ({@code dmodIds},
 * {@code sModIds}, {@code sModdedBuiltInIds}), so a player's or NPC's fitted hullmods — the whole
 * point of a refit — stayed behind on the sender: the receiver rebuilt the stock variant and
 * everything the owner had added was missing, while the ship's weapons and flux did arrive.
 *
 * <p>Covered here: capture with its three subtractions, the wire in both directions (including the
 * pre-R6.2 shape), the structural hash decision, the roster-cache recombination, the inflation latch
 * replay, and the mirror's variant build — mods added on the copy, never on the shared stock object,
 * never twice, and an unknown id costing only itself.
 */
class CoopMirrorHullModsTest {

    private static final List<String> THREE_MODS =
            List.of("armored_mounts", "hardened_subsystems", "unstable_injector");

    // ---- wire -----------------------------------------------------------------------------------

    @Test
    void ordinaryHullmodsSurviveTheRosterRoundTrip() {
        CoopFleetSnapshot.Member member = member("m1", List.of(weapon()), 4, 2, THREE_MODS);

        CoopFleetRoster decoded = CoopFleetRoster.decode(
                CoopFleetRoster.of(snapshot(member)).encode());

        assertEquals(member, decoded.members().get(0));
        assertEquals(THREE_MODS, decoded.members().get(0).hullModIds());
        assertEquals(4, decoded.members().get(0).fluxVents(), "the fit beside it still reads");
    }

    @Test
    void ordinaryHullmodsSurviveTheFullSnapshotEncoding() {
        CoopFleetSnapshot decoded = CoopFleetSnapshot.decodeFull(
                snapshot(member("m1", List.of(weapon()), 4, 2, THREE_MODS)).encodeFull());

        assertEquals(THREE_MODS, decoded.members().get(0).hullModIds());
    }

    @Test
    void theListIsSortedAndDeDuplicatedSoTwoCapturesAgree() {
        // Hullmod iteration order is not part of any contract, and this list feeds the fleet hash.
        CoopFleetSnapshot.Member member = member("m1", List.of(), 0, 0,
                "zeta_mod", "alpha_mod", "zeta_mod", "", "alpha_mod");

        assertEquals(List.of("alpha_mod", "zeta_mod"), member.hullModIds());
    }

    @Test
    void aMemberRecordWithoutTheHullmodFieldStillDecodes() {
        // The pre-R6.2 shape, which wiretap fixtures and recorded bodies write. Its missing trailing
        // field has one reading: nothing to add, i.e. exactly the old stock-variant build.
        List<String> appended = CoopFleetCodec.split(appended(member("m1", List.of(weapon()), 4, 2,
                THREE_MODS)));
        assertEquals(CoopFleetCodec.MEMBER_FIELD_COUNT, appended.size());

        CoopFleetSnapshot.Member decoded = CoopFleetCodec.parseMember(
                appended.subList(0, CoopFleetCodec.MEMBER_FIELD_COUNT_PRE_HULLMODS));

        assertTrue(decoded.hullModIds().isEmpty());
        assertFalse(decoded.hasHullMods());
        assertEquals(List.of(weapon()), decoded.weapons(), "the older prefix still reads");
        assertEquals(4, decoded.fluxVents());
        assertEquals("aggressive", decoded.captainPersonality());
    }

    @Test
    void aDelimiterInsideAHullmodIdCannotSplitTheRecord() {
        // The field goes through escape() like every other string field, so a mod id with a pipe or a
        // comma in it round-trips as one id rather than as two.
        CoopFleetRoster decoded = CoopFleetRoster.decode(CoopFleetRoster.of(
                snapshot(member("m1", List.of(), 0, 0, "weird|mod"))).encode());

        assertEquals(List.of("weird|mod"), decoded.members().get(0).hullModIds());
    }

    // ---- hash -----------------------------------------------------------------------------------

    @Test
    void theHullmodsMoveTheStructuralHash() {
        // The mirror adds them only when it builds the member, so a refit that did not move this hash
        // would reach an already-built mirror never.
        String plain = CoopFleetSnapshot.computeFleetHash(
                List.of(member("m1", List.of(), 0, 0)));
        String one = CoopFleetSnapshot.computeFleetHash(
                List.of(member("m1", List.of(), 0, 0, "armored_mounts")));
        String other = CoopFleetSnapshot.computeFleetHash(
                List.of(member("m1", List.of(), 0, 0, "hardened_subsystems")));

        assertNotEquals(plain, one);
        assertNotEquals(one, other);
    }

    @Test
    void theHashIsOrderIndependentOverTheHullmodList() {
        CoopFleetSnapshot.Member forwards = member("m1", List.of(), 0, 0,
                "armored_mounts", "hardened_subsystems");
        CoopFleetSnapshot.Member backwards = member("m1", List.of(), 0, 0,
                "hardened_subsystems", "armored_mounts");

        assertEquals(CoopFleetSnapshot.computeFleetHash(List.of(forwards)),
                CoopFleetSnapshot.computeFleetHash(List.of(backwards)));
    }

    @Test
    void theCanonicalOrderSeparatesMembersThatDifferOnlyByHullmods() {
        CoopFleetSnapshot.Member plain = member("m1", List.of(), 0, 0);
        CoopFleetSnapshot.Member fitted = member("m1", List.of(), 0, 0, "armored_mounts");

        assertEquals(CoopFleetSnapshot.computeFleetHash(List.of(plain, fitted)),
                CoopFleetSnapshot.computeFleetHash(List.of(fitted, plain)));
    }

    // ---- sender ---------------------------------------------------------------------------------

    @Test
    void captureKeepsOnlyOrdinaryResolvableHullmods() {
        // getHullMods() is everything the variant carries: the hull's own built-ins, the perma-mods
        // that already have wire fields, and the ordinary ones. Only the last group belongs here, and
        // only where this install can resolve the id.
        ShipVariantAPI variant = variantWith(List.of("builtin_mod", "compromised_storage",
                "heavyarmor", "solar_shielding", "unresolvable_mod"), List.of("builtin_mod"));

        List<String> captured = CoopFleetSnapshotFactory.captureHullModIds(variant,
                "compromised_storage", "", "", id -> !id.equals("unresolvable_mod"));

        assertEquals(List.of("heavyarmor", "solar_shielding"), captured);
    }

    @Test
    void theStoryPointedBuiltInsAndSModsAreSubtractedToo() {
        ShipVariantAPI variant = variantWith(
                List.of("heavyarmor", "solar_shielding", "integrated_targeting", "hull_builtin"),
                List.of("hull_builtin"));

        List<String> captured = CoopFleetSnapshotFactory.captureHullModIds(variant,
                "", "solar_shielding", "integrated_targeting", id -> true);

        assertEquals(List.of("heavyarmor"), captured);
    }

    @Test
    void aVariantThatCannotReportItsHullmodsCapturesAsNone() {
        ShipVariantAPI broken = (ShipVariantAPI) Proxy.newProxyInstance(
                ShipVariantAPI.class.getClassLoader(), new Class<?>[] {ShipVariantAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getHullMods" -> throw new IllegalStateException("no hullmods");
                    case "toString" -> "BrokenVariant";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });

        assertEquals(List.of(), CoopFleetSnapshotFactory.captureHullModIds(broken, "", "", "",
                id -> true));
        assertEquals(List.of(), CoopFleetSnapshotFactory.captureHullModIds(null, "", "", "",
                id -> true));
    }

    // ---- receiver -------------------------------------------------------------------------------

    @Test
    void theMirrorAddsTheOwnersHullmodsToACopyOfTheStockVariant() {
        // The stock variant is the spec store's shared object; adding a mod to it would re-arm every
        // ship of that variant in the receiving player's universe.
        List<String> log = new ArrayList<>();
        RecordingVariant stock = new RecordingVariant(List.of("WS 000"), List.of("stock_extra"), log,
                "stock");
        SettingsAPI settings = settings(RecordingVariant.proxy(stock), log);

        ShipVariantAPI built = CoopFleetMirror.buildFittedVariant(
                member("m1", List.of(weapon()), 4, 2, THREE_MODS), "wolf_Assault", settings,
                id -> true);

        assertNotNull(built);
        for (String id : THREE_MODS) {
            assertTrue(log.contains("clone:addMod:" + id), "owner's hullmod missing: " + id);
        }
        assertTrue(log.contains("clone:weapon:WS 000=lightpd"), "the fit is still laid down");
        assertTrue(log.stream().noneMatch(call -> call.startsWith("stock:")
                        && !call.equals("stock:clone")),
                "the shared stock variant must not be mutated: " + log);
        assertTrue(stock.hullMods().equals(List.of("stock_extra")),
                "the stock object kept exactly the hullmods it started with: " + stock.hullMods());
    }

    @Test
    void aHullmodsOnlyMemberStillGoesThroughTheVariantPath() {
        // A ship whose owner only bolted on hullmods and left the stock weapons alone: the mods have
        // to apply, and the stock loadout must NOT be cleared (hasFit() is the weapons question).
        List<String> log = new ArrayList<>();
        RecordingVariant stock = new RecordingVariant(List.of("WS 000", "WS 001"), List.of(), log,
                "stock");
        SettingsAPI settings = settings(RecordingVariant.proxy(stock), log);
        CoopFleetSnapshot.Member member = member("m1", List.of(), 0, 0, "armored_mounts");

        assertTrue(CoopFleetMirror.carriesStreamedVariantState(member));
        ShipVariantAPI built = CoopFleetMirror.buildFittedVariant(member, "wolf_Assault", settings,
                id -> true);

        assertNotNull(built);
        assertTrue(log.contains("clone:addMod:armored_mounts"));
        assertTrue(log.stream().noneMatch(call -> call.startsWith("clone:clear:")),
                "no streamed weapons means no reason to clear the stock ones: " + log);
        assertTrue(log.stream().noneMatch(call -> call.startsWith("clone:weapon:")),
                "nothing to mount: " + log);
    }

    @Test
    void aMemberWithNeitherFitNorHullmodsKeepsTheStockBuild() {
        CoopFleetSnapshot.Member plain = member("m1", List.of(), 0, 0);

        assertFalse(CoopFleetMirror.carriesStreamedVariantState(plain));
        assertNull(CoopFleetMirror.buildFittedVariant(plain, "wolf_Assault", settingsThatMustNotBeAsked(),
                id -> true));
    }

    @Test
    void anUnknownHullmodIsSkippedAndTheRestStillApply() {
        List<String> log = new ArrayList<>();
        RecordingVariant target = new RecordingVariant(List.of(), List.of(), log, "v");
        ShipVariantAPI variant = RecordingVariant.proxy(target);

        List<String> skipped = CoopFleetMirror.applyPlainHullMods(variant,
                List.of("armored_mounts", "ghost_mod", "hardened_subsystems"),
                id -> !id.equals("ghost_mod"));

        assertEquals(List.of("ghost_mod"), skipped);
        assertEquals(List.of("armored_mounts", "hardened_subsystems"), target.hullMods());
    }

    @Test
    void aHullmodTheVariantAlreadyCarriesIsNotAddedTwice() {
        // Two sources of a duplicate: the id the stock variant already had, and the same id twice in
        // the wire list (the record de-duplicates, but the apply must not depend on that).
        List<String> log = new ArrayList<>();
        RecordingVariant target = new RecordingVariant(List.of(), List.of("stock_extra"), log, "v");
        ShipVariantAPI variant = RecordingVariant.proxy(target);

        List<String> skipped = CoopFleetMirror.applyPlainHullMods(variant,
                List.of("stock_extra", "armored_mounts", "armored_mounts"), id -> true);

        assertEquals(List.of(), skipped);
        assertEquals(List.of("stock_extra", "armored_mounts"), target.hullMods());
        assertEquals(1, log.stream().filter(call -> call.equals("v:addMod:armored_mounts")).count(),
                "the duplicate must not be added a second time: " + log);
    }

    @Test
    void aRefusedHullmodCostsOnlyItself() {
        List<String> log = new ArrayList<>();
        ShipVariantAPI variant = (ShipVariantAPI) Proxy.newProxyInstance(
                ShipVariantAPI.class.getClassLoader(), new Class<?>[] {ShipVariantAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hasHullMod" -> false;
                    case "addMod" -> {
                        if ("refused_mod".equals(args[0])) {
                            throw new IllegalStateException("incompatible hullmod");
                        }
                        log.add("addMod:" + args[0]);
                        yield null;
                    }
                    case "toString" -> "RefusingVariant";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });

        List<String> skipped = CoopFleetMirror.applyPlainHullMods(variant,
                List.of("refused_mod", "armored_mounts"), id -> true);

        assertEquals(List.of("refused_mod"), skipped);
        assertEquals(List.of("addMod:armored_mounts"), log);
    }

    @Test
    void anEmptyListNeverTouchesTheVariant() {
        List<String> log = new ArrayList<>();
        RecordingVariant target = new RecordingVariant(List.of(), List.of(), log, "v");

        assertEquals(List.of(), CoopFleetMirror.applyPlainHullMods(
                RecordingVariant.proxy(target), List.of(), id -> true));
        assertEquals(List.of(), CoopFleetMirror.applyPlainHullMods(null, THREE_MODS, id -> true));
        assertEquals(List.of(), log);
    }

    // ---- the two Member rebuilders ---------------------------------------------------------------

    @Test
    void theRosterCacheRecombinationKeepsTheHullmods() {
        // The 10 Hz tick is CR/hull only; a recombination that rebuilt the member without its hullmods
        // would strip them off every mirror at tick rate.
        CoopFleetSnapshot snapshot = snapshot(member("m1", List.of(weapon()), 0, 0, THREE_MODS));
        CoopRosterCache cache = new CoopRosterCache();
        cache.accept(CoopFleetRoster.of(snapshot));

        CoopFleetSnapshot composed = cache.compose(CoopFleetSnapshot.Tick.of(snapshot),
                "p1", "Ayo", 0L);

        assertEquals(THREE_MODS, composed.members().get(0).hullModIds());
        assertEquals(snapshot.fleetHash16(), composed.fleetHash16());
    }

    @Test
    void theInflationLatchReplaysTheHullmodsOffTheLatchedShape() {
        CoopInflationLatch latch = new CoopInflationLatch();
        Object fleet = new Object();
        CoopFleetSnapshot.Member inflated = new CoopFleetSnapshot.Member("m1", "atlas_default_D",
                "atlas_default_D", "ISS Fang", "", 1f, 1f, "compromised_storage", "", "", false,
                0, "", "", List.of(weapon()), 12, 8, THREE_MODS);
        CoopFleetSnapshot.Member deflated = new CoopFleetSnapshot.Member("m1", "atlas",
                "atlas_Standard", "ISS Fang", "", 1f, 1f);

        latch.reconcile(fleet, true, List.of(inflated));
        List<CoopFleetSnapshot.Member> replayed = latch.reconcile(fleet, false, List.of(deflated));

        assertEquals(THREE_MODS, replayed.get(0).hullModIds());
        assertEquals(List.of(weapon()), replayed.get(0).weapons());
        assertEquals(CoopFleetSnapshot.computeFleetHash(List.of(inflated)),
                CoopFleetSnapshot.computeFleetHash(replayed));
    }

    @Test
    void theOlderConstructorsStillMeanNoOrdinaryHullmods() {
        // Every call site, fixture and recorded body that predates the field.
        CoopFleetSnapshot.Member preFit = new CoopFleetSnapshot.Member("m1", "wolf", "wolf_Assault",
                "Fang", "", 1f, 1f, "", "", "", false, 0, "", "");
        CoopFleetSnapshot.Member withFit = new CoopFleetSnapshot.Member("m1", "wolf", "wolf_Assault",
                "Fang", "", 1f, 1f, "", "", "", false, 0, "", "", List.of(weapon()), 1, 1);
        CoopFleetSnapshot.Member shortShape = new CoopFleetSnapshot.Member("m1", "wolf",
                "wolf_Assault", "Fang", "", 1f, 1f);

        for (CoopFleetSnapshot.Member member : List.of(preFit, withFit, shortShape)) {
            assertEquals(List.of(), member.hullModIds());
            assertFalse(member.hasHullMods());
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private static CoopFleetSnapshot.WeaponSlot weapon() {
        return new CoopFleetSnapshot.WeaponSlot("WS 000", "lightpd");
    }

    /** {@link CoopFleetCodec#appendMember} writes to a builder; the tests want the string. */
    private static String appended(CoopFleetSnapshot.Member member) {
        StringBuilder out = new StringBuilder();
        CoopFleetCodec.appendMember(out, member);
        return out.toString();
    }

    private static CoopFleetSnapshot.Member member(String id,
                                                   List<CoopFleetSnapshot.WeaponSlot> weapons,
                                                   int vents, int caps, String... hullMods) {
        return member(id, weapons, vents, caps, List.of(hullMods));
    }

    private static CoopFleetSnapshot.Member member(String id,
                                                   List<CoopFleetSnapshot.WeaponSlot> weapons,
                                                   int vents, int caps, List<String> hullMods) {
        return new CoopFleetSnapshot.Member(id, "wolf", "wolf_Assault", "ISS Fang", "", 0.8f, 0.9f,
                "", "", "", false, 3, "aggressive", "helmsmanship:1", weapons, vents, caps,
                hullMods);
    }

    private static CoopFleetSnapshot snapshot(CoopFleetSnapshot.Member... members) {
        return CoopFleetSnapshot.create("p1", "Ayo", "loc", 1f, 2f, 3f, 4f, "player", true,
                new CoopSensorSync.Profile(300f, 0f, 0f, 1f, 200f), List.of(members), true, "", 0);
    }

    /** A live variant carrying {@code hullMods}, whose hull spec builds in {@code builtIns}. */
    private static ShipVariantAPI variantWith(List<String> hullMods, List<String> builtIns) {
        ShipHullSpecAPI hull = (ShipHullSpecAPI) Proxy.newProxyInstance(
                ShipHullSpecAPI.class.getClassLoader(), new Class<?>[] {ShipHullSpecAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getBuiltInMods" -> builtIns;
                    case "toString" -> "FakeHull";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        return (ShipVariantAPI) Proxy.newProxyInstance(
                ShipVariantAPI.class.getClassLoader(), new Class<?>[] {ShipVariantAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getHullMods" -> hullMods;
                    case "getHullSpec" -> hull;
                    case "toString" -> "LiveVariant";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    /** Settings offering exactly one variant object, recording what the fit path asked for. */
    private static SettingsAPI settings(ShipVariantAPI variant, List<String> log) {
        return (SettingsAPI) Proxy.newProxyInstance(
                SettingsAPI.class.getClassLoader(), new Class<?>[] {SettingsAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getVariant" -> variant;
                    case "toString" -> "HullModSettings";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    /** Settings that fails the test if the variant path even asks for a variant. */
    private static SettingsAPI settingsThatMustNotBeAsked() {
        return (SettingsAPI) Proxy.newProxyInstance(
                SettingsAPI.class.getClassLoader(), new Class<?>[] {SettingsAPI.class},
                (proxy, method, args) -> {
                    throw new AssertionError("a member with neither fit nor hullmods must not consult"
                            + " the spec store: " + method.getName());
                });
    }

    /**
     * A recording {@link ShipVariantAPI} that owns a real hullmod set: {@code hasHullMod} answers from
     * it and {@code addMod} writes into it, so "added twice" and "already carried" are observable
     * rather than assumed. {@code clone()} returns a fresh recorder with its own copy of the set.
     */
    private static final class RecordingVariant implements InvocationHandler {
        private final List<String> fittedSlots;
        private final List<String> hullMods;
        private final List<String> log;
        private final String label;

        RecordingVariant(List<String> fittedSlots, List<String> hullMods, List<String> log,
                         String label) {
            this.fittedSlots = List.copyOf(fittedSlots);
            this.hullMods = new ArrayList<>(hullMods);
            this.log = log;
            this.label = label;
        }

        static ShipVariantAPI proxy(RecordingVariant handler) {
            return (ShipVariantAPI) Proxy.newProxyInstance(ShipVariantAPI.class.getClassLoader(),
                    new Class<?>[] {ShipVariantAPI.class}, handler);
        }

        List<String> hullMods() {
            return List.copyOf(hullMods);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "getFittedWeaponSlots":
                    return new ArrayList<>(fittedSlots);
                case "clearSlot":
                    log.add(label + ":clear:" + args[0]);
                    return null;
                case "addWeapon":
                    log.add(label + ":weapon:" + args[0] + "=" + args[1]);
                    return null;
                case "setNumFluxVents":
                    log.add(label + ":vents:" + args[0]);
                    return null;
                case "setNumFluxCapacitors":
                    log.add(label + ":caps:" + args[0]);
                    return null;
                case "setSource":
                    log.add(label + ":source:" + args[0]);
                    return null;
                case "hasHullMod":
                    return hullMods.contains(args[0]);
                case "addMod":
                    log.add(label + ":addMod:" + args[0]);
                    hullMods.add((String) args[0]);
                    return null;
                case "clone": {
                    RecordingVariant copy = new RecordingVariant(fittedSlots, hullMods, log, "clone");
                    log.add(label + ":clone");
                    return proxy(copy);
                }
                case "toString":
                    return "RecordingVariant(" + label + ")";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    return ProxyDefaults.defaultValue(method.getReturnType());
            }
        }
    }
}
