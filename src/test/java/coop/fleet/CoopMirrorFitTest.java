package coop.fleet;

import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.loading.VariantSource;
import coop.testing.ProxyDefaults;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The 2026-11-29 "ships without a fit" fix: the player's real weapons-by-slot, vents and capacitors
 * ride the roster next to the stock variant id, and the receiving mirror lays them onto the ship it
 * builds. Before this the wire carried only an install-stock variant id, and a player's own refit has
 * a runtime id no other install can resolve — so the ally's ships arrived with the stock loadout, or
 * with none at all when even that variant was missing.
 *
 * <p>Covered here: capture off a live variant, the wire in both directions (including the pre-fit
 * shape), the structural hash decision, the roster-cache recombination, and the mirror's variant
 * build — stock-clone path, hull fallback, and the no-fit path that must keep the old behaviour.
 */
class CoopMirrorFitTest {

    private static final List<CoopFleetSnapshot.WeaponSlot> FIVE_SLOTS = List.of(
            new CoopFleetSnapshot.WeaponSlot("WS 000", "lightpd"),
            new CoopFleetSnapshot.WeaponSlot("WS 001", "lightpd"),
            new CoopFleetSnapshot.WeaponSlot("WS 002", "harpoon"),
            new CoopFleetSnapshot.WeaponSlot("WS 003", "sabot"),
            new CoopFleetSnapshot.WeaponSlot("WS 004", "annihilator"));

    // ---- wire -----------------------------------------------------------------------------------

    @Test
    void theFitSurvivesTheRosterRoundTrip() {
        CoopFleetSnapshot.Member member = member("m1", FIVE_SLOTS, 14, 9);

        CoopFleetRoster decoded = CoopFleetRoster.decode(
                CoopFleetRoster.of(snapshot(member)).encode());

        assertEquals(member, decoded.members().get(0));
        assertEquals(FIVE_SLOTS, decoded.members().get(0).weapons(), "slot order must survive");
        assertEquals(14, decoded.members().get(0).fluxVents());
        assertEquals(9, decoded.members().get(0).fluxCaps());
    }

    @Test
    void theFitSurvivesTheFullSnapshotEncoding() {
        CoopFleetSnapshot decoded = CoopFleetSnapshot.decodeFull(
                snapshot(member("m1", FIVE_SLOTS, 14, 9)).encodeFull());

        assertEquals(FIVE_SLOTS, decoded.members().get(0).weapons());
        assertEquals(14, decoded.members().get(0).fluxVents());
        assertEquals(9, decoded.members().get(0).fluxCaps());
    }

    @Test
    void theRosterCacheRecombinationKeepsTheFit() {
        // The 10 Hz tick is CR/hull only; the mirror sees the cached roster recombined with it. A
        // recombination that rebuilt the member without its fit would undo the fix on every tick.
        CoopFleetSnapshot snapshot = snapshot(member("m1", FIVE_SLOTS, 14, 9));
        CoopRosterCache cache = new CoopRosterCache();
        cache.accept(CoopFleetRoster.of(snapshot));

        CoopFleetSnapshot composed = cache.compose(CoopFleetSnapshot.Tick.of(snapshot),
                "p1", "Ayo", 0L);

        assertEquals(FIVE_SLOTS, composed.members().get(0).weapons());
        assertEquals(14, composed.members().get(0).fluxVents());
        assertEquals(9, composed.members().get(0).fluxCaps());
    }

    @Test
    void aMemberRecordWithoutFitFieldsStillDecodes() {
        // The pre-fit fourteen-field shape, which wiretap fixtures and recorded bodies write. Its
        // missing trailing block has one reading: no fit to apply, i.e. the old stock-variant build.
        List<String> appended = CoopFleetCodec.split(
                appended(member("m1", FIVE_SLOTS, 14, 9)));
        List<String> preFit = appended.subList(0, CoopFleetCodec.MEMBER_FIELD_COUNT_PRE_FIT);

        CoopFleetSnapshot.Member decoded = CoopFleetCodec.parseMember(preFit);

        assertTrue(decoded.weapons().isEmpty());
        assertEquals(0, decoded.fluxVents());
        assertEquals(0, decoded.fluxCaps());
        assertFalse(decoded.hasFit());
        assertEquals("aggressive", decoded.captainPersonality(), "the older prefix still reads");
        assertEquals("helmsmanship:1", decoded.captainSkills());
    }

    @Test
    void aMalformedWeaponPairIsSkippedRatherThanDroppingTheShip() {
        List<CoopFleetSnapshot.WeaponSlot> parsed = CoopFleetCodec.parseWeapons(
                "WS 000:lightpd,,junk,WS 001:,WS 002:harpoon");

        assertEquals(List.of(new CoopFleetSnapshot.WeaponSlot("WS 000", "lightpd"),
                new CoopFleetSnapshot.WeaponSlot("WS 002", "harpoon")), parsed);
        assertEquals(List.of(), CoopFleetCodec.parseWeapons(""));
        assertEquals(List.of(), CoopFleetCodec.parseWeapons(null));
    }

    @Test
    void delimitersInsideFitIdsSurviveTheRoundTrip() {
        // The fit field as a whole goes through the codec's escape() like every other string field,
        // so a mod id containing a pipe or newline cannot split the member record.
        CoopFleetSnapshot.WeaponSlot awkward =
                new CoopFleetSnapshot.WeaponSlot("WS|000", "light\npd");

        CoopFleetRoster decoded = CoopFleetRoster.decode(CoopFleetRoster.of(
                snapshot(member("m1", List.of(awkward), 1, 2))).encode());

        assertEquals(List.of(awkward), decoded.members().get(0).weapons());
    }

    // ---- hash -----------------------------------------------------------------------------------

    @Test
    void theFitMovesTheStructuralHash() {
        // The mirror lays a fit down only when a member is built, so a refit that did not move this
        // hash would reach an already-built mirror never.
        String plain = CoopFleetSnapshot.computeFleetHash(List.of(member("m1", List.of(), 0, 0)));
        String weapons = CoopFleetSnapshot.computeFleetHash(List.of(member("m1", FIVE_SLOTS, 0, 0)));
        String vents = CoopFleetSnapshot.computeFleetHash(List.of(member("m1", List.of(), 1, 0)));
        String caps = CoopFleetSnapshot.computeFleetHash(List.of(member("m1", List.of(), 0, 1)));
        String secondWeapon = CoopFleetSnapshot.computeFleetHash(List.of(member("m1",
                List.of(new CoopFleetSnapshot.WeaponSlot("WS 000", "harpoon")), 0, 0)));

        assertNotEquals(plain, weapons);
        assertNotEquals(plain, vents);
        assertNotEquals(plain, caps);
        assertNotEquals(weapons, secondWeapon);
    }

    @Test
    void theCanonicalOrderSeparatesMembersThatDifferOnlyByFit() {
        // The hash is order-independent, so the comparator has to look at the fit too; otherwise two
        // otherwise-identical ships would hash in capture order and a reorder alone would rebuild.
        CoopFleetSnapshot.Member light = member("m1",
                List.of(new CoopFleetSnapshot.WeaponSlot("WS 000", "lightpd")), 0, 0);
        CoopFleetSnapshot.Member harpoon = member("m1",
                List.of(new CoopFleetSnapshot.WeaponSlot("WS 000", "harpoon")), 0, 0);

        int[] order = CoopFleetSnapshot.canonicalOrderIndexes(List.of(light, harpoon));

        assertEquals(1, order[0], "harpoon sorts before lightpd");
        assertEquals(0, order[1]);
        assertEquals(CoopFleetSnapshot.computeFleetHash(List.of(light, harpoon)),
                CoopFleetSnapshot.computeFleetHash(List.of(harpoon, light)));
    }

    // ---- sender ---------------------------------------------------------------------------------

    @Test
    void weaponsAreCapturedInSlotOrderAndUnreadableSlotsAreSkipped() {
        Map<String, String> fitted = new LinkedHashMap<>();
        fitted.put("WS 000", "lightpd");
        fitted.put("WS 001", "harpoon");
        ShipVariantAPI variant = variant(fitted, List.of("WS 000", "WS 001", "WS 002"), 12, 7);

        List<CoopFleetSnapshot.WeaponSlot> weapons = CoopFleetSnapshotFactory.captureWeapons(variant);

        assertEquals(List.of(new CoopFleetSnapshot.WeaponSlot("WS 000", "lightpd"),
                new CoopFleetSnapshot.WeaponSlot("WS 001", "harpoon")), weapons,
                "a slot with no readable weapon id is skipped, the rest keep slot order");
        assertEquals(12, CoopFleetSnapshotFactory.captureFluxVents(variant));
        assertEquals(7, CoopFleetSnapshotFactory.captureFluxCaps(variant));
    }

    @Test
    void aVariantThatCannotReportItsFitCapturesAsNoFit() {
        // Best-effort like every other per-member read: the ship replicates stock rather than costing
        // the roster a member.
        ShipVariantAPI broken = (ShipVariantAPI) Proxy.newProxyInstance(
                ShipVariantAPI.class.getClassLoader(), new Class<?>[] {ShipVariantAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFittedWeaponSlots" -> throw new IllegalStateException("no slots");
                    case "getNumFluxVents", "getNumFluxCapacitors" ->
                            throw new IllegalStateException("no flux");
                    case "toString" -> "BrokenVariant";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });

        assertEquals(List.of(), CoopFleetSnapshotFactory.captureWeapons(broken));
        assertEquals(0, CoopFleetSnapshotFactory.captureFluxVents(broken));
        assertEquals(0, CoopFleetSnapshotFactory.captureFluxCaps(broken));
        assertEquals(List.of(), CoopFleetSnapshotFactory.captureWeapons(null));
    }

    // ---- receiver -------------------------------------------------------------------------------

    @Test
    void aMemberWithoutFitIsNotBuiltThroughTheFitPath() {
        // The pre-fit wire shape: nothing to lay down, so the mirror must keep the stock-variant build
        // it has always done rather than inventing a fit.
        CoopFleetSnapshot.Member plain = member("m1", List.of(), 0, 0);

        assertFalse(plain.hasFit());
        assertNull(CoopFleetMirror.buildFittedVariant(plain, "wolf_Assault",
                settingsThatMustNotBeAsked()));
        assertNull(CoopFleetMirror.buildFittedVariant(plain, "wolf_Assault", null));

        List<String> log = new ArrayList<>();
        RecordingVariant inner = new RecordingVariant(List.of("WS 000"), log, "variant");
        assertFalse(CoopFleetMirror.applyStreamedFit(RecordingVariant.proxy(inner), plain));
        assertEquals(List.of(), log, "an empty fit must not touch the variant at all");
    }

    @Test
    void theMirrorLaysTheOwnersFitOntoACopyOfTheStockVariant() {
        // The stock variant is the spec store's shared object; mutating it would re-arm every ship of
        // that variant in the receiving player's universe. clone() is the copy, and the owner's slots
        // replace the stock loadout rather than being merged into it.
        List<String> log = new ArrayList<>();
        ShipVariantAPI stock = RecordingVariant.proxy(
                new RecordingVariant(List.of("WS 000", "WS 001"), log, "stock"));
        SettingsAPI settings = settings(stock, null, log);

        ShipVariantAPI built = CoopFleetMirror.buildFittedVariant(
                member("m1", FIVE_SLOTS, 14, 9), "wolf_Assault", settings);

        assertNotNull(built);
        assertNotEquals(stock, built);
        assertTrue(log.contains("clone:clear:WS 000"));
        assertTrue(log.contains("clone:clear:WS 001"));
        for (CoopFleetSnapshot.WeaponSlot weapon : FIVE_SLOTS) {
            assertTrue(log.contains("clone:weapon:" + weapon.slotId() + "=" + weapon.weaponId()),
                    "owner's slot missing: " + weapon);
        }
        assertEquals("clone:source:" + VariantSource.REFIT, log.get(0),
                "the runtime variant is a refit, not a spec-store stock variant");
        assertEquals("clone:vents:14", log.get(log.size() - 2));
        assertEquals("clone:caps:9", log.get(log.size() - 1));
        assertFalse(log.stream().anyMatch(call -> call.startsWith("stock:")),
                "the shared stock variant must not be mutated: " + log);
    }

    @Test
    void aFittedMemberFallsBackToAnEmptyVariantOnItsHull() {
        // When the spec store cannot hand over the variant object (a hull variant id, a re-resolved
        // D hull), a hull spec is enough to build from — and the fit is still the owner's.
        List<String> log = new ArrayList<>();
        ShipHullSpecAPI hull = (ShipHullSpecAPI) Proxy.newProxyInstance(
                ShipHullSpecAPI.class.getClassLoader(), new Class<?>[] {ShipHullSpecAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "toString" -> "FakeHull";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        SettingsAPI settings = settings(null, hull, log);

        ShipVariantAPI built = CoopFleetMirror.buildFittedVariant(
                member("m1", FIVE_SLOTS, 3, 4), "wolf_Hull", settings);

        assertNotNull(built);
        assertTrue(log.contains("emptyVariant:wolf_coop_mirror"));
        assertTrue(log.contains("empty:weapon:WS 002=harpoon"));
        assertEquals("empty:vents:3", log.get(log.size() - 2));
        assertEquals("empty:caps:4", log.get(log.size() - 1));
    }

    @Test
    void theInflationLatchReplaysTheFitOffTheLatchedShape() {
        // An NPC fleet flips between the inflated fit and the spawner's stock roster; the latch
        // replays the fitted shape so the wire never sees the stripped one. The fit is part of that
        // shape now, and a replay that dropped it would strip the loadout on the way to the mirror.
        CoopInflationLatch latch = new CoopInflationLatch();
        Object fleet = new Object();
        CoopFleetSnapshot.Member inflated = new CoopFleetSnapshot.Member("m1", "atlas_default_D",
                "atlas_default_D", "ISS Fang", "", 1f, 1f, "compromised_storage", "", "", false,
                0, "", "", FIVE_SLOTS, 12, 8);
        CoopFleetSnapshot.Member deflated = new CoopFleetSnapshot.Member("m1", "atlas",
                "atlas_Standard", "ISS Fang", "", 1f, 1f);

        latch.reconcile(fleet, true, List.of(inflated));
        List<CoopFleetSnapshot.Member> replayed = latch.reconcile(fleet, false, List.of(deflated));

        assertEquals(FIVE_SLOTS, replayed.get(0).weapons());
        assertEquals(12, replayed.get(0).fluxVents());
        assertEquals(8, replayed.get(0).fluxCaps());
    }

    // ---- helpers ---------------------------------------------------------------------------------

    /** {@link CoopFleetCodec#appendMember} writes to a builder; the tests want the string. */
    private static String appended(CoopFleetSnapshot.Member member) {
        StringBuilder out = new StringBuilder();
        CoopFleetCodec.appendMember(out, member);
        return out.toString();
    }

    private static CoopFleetSnapshot.Member member(String id,
                                                   List<CoopFleetSnapshot.WeaponSlot> weapons,
                                                   int vents, int caps) {
        return new CoopFleetSnapshot.Member(id, "wolf", "wolf_Assault", "ISS Fang", "",
                0.8f, 0.9f, "", "", "", false, 3, "aggressive", "helmsmanship:1",
                weapons, vents, caps);
    }

    private static CoopFleetSnapshot snapshot(CoopFleetSnapshot.Member... members) {
        return CoopFleetSnapshot.create("p1", "Ayo", "loc", 1f, 2f, 3f, 4f, "player", true,
                new CoopSensorSync.Profile(300f, 0f, 0f, 1f, 200f), List.of(members), true, "", 0);
    }

    /**
     * A live variant standing in for an owner's refit: reports {@code fittedSlots}, a weapon id per
     * slot from {@code weaponIds}, and the two flux counts.
     */
    private static ShipVariantAPI variant(Map<String, String> weaponIds, List<String> fittedSlots,
                                          int vents, int caps) {
        return (ShipVariantAPI) Proxy.newProxyInstance(
                ShipVariantAPI.class.getClassLoader(), new Class<?>[] {ShipVariantAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFittedWeaponSlots" -> fittedSlots;
                    case "getWeaponId" -> weaponIds.get((String) args[0]);
                    case "getNumFluxVents" -> vents;
                    case "getNumFluxCapacitors" -> caps;
                    case "toString" -> "LiveVariant";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    /** Settings offering exactly one variant object and/or one hull spec, recording the calls. */
    private static SettingsAPI settings(ShipVariantAPI variant, ShipHullSpecAPI hull,
                                        List<String> log) {
        return (SettingsAPI) Proxy.newProxyInstance(
                SettingsAPI.class.getClassLoader(), new Class<?>[] {SettingsAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getVariant" -> variant;
                    case "getHullSpec" -> hull;
                    case "createEmptyVariant" -> {
                        log.add("emptyVariant:" + args[0]);
                        yield RecordingVariant.proxy(new RecordingVariant(List.of(), log, "empty"));
                    }
                    case "toString" -> "FitSettings";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    /** Settings that fails the test if the fit path even asks for a variant. */
    private static SettingsAPI settingsThatMustNotBeAsked() {
        return (SettingsAPI) Proxy.newProxyInstance(
                SettingsAPI.class.getClassLoader(), new Class<?>[] {SettingsAPI.class},
                (proxy, method, args) -> {
                    throw new AssertionError("a member with no fit must not consult the spec store: "
                            + method.getName());
                });
    }

    /**
     * A recording {@link ShipVariantAPI}: every write lands in the shared {@code log} tagged with this
     * variant's label, so a test can tell the stock object from the copy the mirror is allowed to
     * mutate. {@code clone()} returns a fresh recorder labelled {@code clone}.
     */
    private static final class RecordingVariant implements InvocationHandler {
        private final List<String> fittedSlots;
        private final List<String> log;
        private final String label;

        RecordingVariant(List<String> fittedSlots, List<String> log, String label) {
            this.fittedSlots = List.copyOf(fittedSlots);
            this.log = log;
            this.label = label;
        }

        static ShipVariantAPI proxy(RecordingVariant handler) {
            return (ShipVariantAPI) Proxy.newProxyInstance(ShipVariantAPI.class.getClassLoader(),
                    new Class<?>[] {ShipVariantAPI.class}, handler);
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
                case "clone":
                    return proxy(new RecordingVariant(fittedSlots, log, "clone"));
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
