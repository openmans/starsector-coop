package coop.fleet;

import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.loading.WeaponGroupSpec;
import com.fs.starfarer.api.loading.WeaponGroupType;
import coop.testing.ProxyDefaults;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R6.3: the owner's firing groups ride the roster and are rebuilt on the mirror index for index.
 *
 * <p>Weapons already travelled (0.2.44) and hullmods after them (R6.2), but the slot → group →
 * autofire binding was still assembled by the engine on each side from whatever variant that side
 * held. The guest's input stream carries {@code selectedGroup} and an {@code autofireMask}, which are
 * <em>indices</em>: a guest whose variant merged a Conquest's four alternating broadside groups into
 * one fired the owner's group 4 against group 1's weapons.
 *
 * <p>Covered here: the wire in both directions (including the pre-R6.3 shape and a broken entry), the
 * structural hash, capture off a live variant, the roster-cache recombination, the inflation latch,
 * and the mirror's rebuild — order kept, unknown slots skipped without losing their group, an empty
 * group keeping its index, and an absent list meaning "the engine's own groups, untouched".
 */
class CoopMirrorWeaponGroupsTest {

    /** Three groups of the two types, autofire on and off, slots in the owner's order. */
    private static final List<CoopFleetSnapshot.WeaponGroup> LAYOUT = List.of(
            new CoopFleetSnapshot.WeaponGroup("LINKED", true, List.of("WS 000", "WS 001")),
            new CoopFleetSnapshot.WeaponGroup("ALTERNATING", false, List.of("WS 002", "WS 003")),
            new CoopFleetSnapshot.WeaponGroup("ALTERNATING", true, List.of("WS 004")));

    // ---- wire -----------------------------------------------------------------------------------

    @Test
    void theOwnersFiringGroupsSurviveTheRosterRoundTrip() {
        CoopFleetSnapshot.Member member = member("m1", LAYOUT);

        CoopFleetRoster decoded = CoopFleetRoster.decode(
                CoopFleetRoster.of(snapshot(member)).encode());

        assertEquals(member, decoded.members().get(0));
        assertEquals(LAYOUT, decoded.members().get(0).weaponGroups());
        assertEquals("ALTERNATING", decoded.members().get(0).weaponGroups().get(1).type());
        assertFalse(decoded.members().get(0).weaponGroups().get(1).autofire());
        assertEquals(List.of("WS 002", "WS 003"),
                decoded.members().get(0).weaponGroups().get(1).slots());
        assertEquals(4, decoded.members().get(0).fluxVents(), "the fit beside it still reads");
        assertEquals(List.of("heavyarmor"), decoded.members().get(0).hullModIds(),
                "the R6.2 field beside it still reads");
    }

    @Test
    void theGroupsSurviveTheFullSnapshotEncoding() {
        CoopFleetSnapshot decoded = CoopFleetSnapshot.decodeFull(
                snapshot(member("m1", LAYOUT)).encodeFull());

        assertEquals(LAYOUT, decoded.members().get(0).weaponGroups());
    }

    @Test
    void theGroupEncodingIsOrderPreserving() {
        // The order is the payload: index 0 is the engine's group 1. A sorted encoding would produce
        // the same bytes for two layouts that fire differently.
        String forwards = CoopFleetCodec.encodeWeaponGroups(LAYOUT);
        List<CoopFleetSnapshot.WeaponGroup> reversed = new ArrayList<>(LAYOUT);
        Collections.reverse(reversed);

        assertNotEquals(forwards, CoopFleetCodec.encodeWeaponGroups(reversed));
        assertEquals(LAYOUT, CoopFleetCodec.parseWeaponGroups(forwards));
        assertEquals(reversed, CoopFleetCodec.parseWeaponGroups(
                CoopFleetCodec.encodeWeaponGroups(reversed)));
    }

    @Test
    void aMemberRecordWithoutTheGroupsFieldStillDecodes() {
        // The pre-R6.3 shape, which wiretap fixtures and recorded bodies write. Its missing trailing
        // field has one reading: "this sender did not send its layout", i.e. leave the engine's own.
        List<String> appended = CoopFleetCodec.split(appended(member("m1", LAYOUT)));
        assertEquals(CoopFleetCodec.MEMBER_FIELD_COUNT, appended.size());

        CoopFleetSnapshot.Member decoded = CoopFleetCodec.parseMember(
                appended.subList(0, CoopFleetCodec.MEMBER_FIELD_COUNT_PRE_GROUPS));

        assertTrue(decoded.weaponGroups().isEmpty());
        assertFalse(decoded.hasWeaponGroups());
        assertEquals(4, decoded.fluxVents(), "the older prefix still reads");
        assertEquals(List.of("heavyarmor"), decoded.hullModIds(), "R6.2's field still reads");
        assertTrue(decoded.hasFit());
    }

    @Test
    void aBrokenGroupEntryIsDroppedAndTheOthersKeepTheirOrder() {
        // Entries are typed, so a frame that lost a separator can only be reported, not repaired. The
        // readable ones stay in wire order so that group N is still the sender's group N.
        List<CoopFleetSnapshot.WeaponGroup> groups = CoopFleetCodec.parseWeaponGroups(
                "LINKED:1:WS 000;garbage;:1:WS 009;ALTERNATING:0:WS 001,WS 002;LINKED:0");

        assertEquals(2, groups.size());
        assertEquals("LINKED", groups.get(0).type());
        assertEquals("ALTERNATING", groups.get(1).type());
        assertEquals(List.of("WS 001", "WS 002"), groups.get(1).slots());
    }

    @Test
    void aGroupWithNoSlotsRoundTripsAsAnEmptyGroup() {
        // A group can legitimately hold no slots; it still occupies an index, so it must not vanish
        // from the middle of the list.
        List<CoopFleetSnapshot.WeaponGroup> groups = List.of(
                new CoopFleetSnapshot.WeaponGroup("LINKED", true, List.of()),
                new CoopFleetSnapshot.WeaponGroup("ALTERNATING", false, List.of("WS 001")));

        assertEquals(groups, CoopFleetCodec.parseWeaponGroups(
                CoopFleetCodec.encodeWeaponGroups(groups)));
    }

    @Test
    void anUnknownGroupTypeIsKeptByName() {
        // The DTO does not know the engine enum, so a type this build has never seen travels intact
        // and is decided at apply time instead of being silently folded into one of the two here.
        List<CoopFleetSnapshot.WeaponGroup> groups = CoopFleetCodec.parseWeaponGroups(
                "SYNCHRONIZED:1:WS 000");

        assertEquals(1, groups.size());
        assertEquals("SYNCHRONIZED", groups.get(0).type());
        assertTrue(groups.get(0).autofire());
    }

    @Test
    void aDelimiterInsideASlotCannotSplitTheRecord() {
        // The field goes through escape() like every other string field, so a slot id with a pipe in
        // it (a mod's, in principle) round-trips as one slot rather than as two members.
        CoopFleetSnapshot.Member member = member("m1", List.of(
                new CoopFleetSnapshot.WeaponGroup("LINKED", true, List.of("WS 000", "odd|slot"))));

        CoopFleetRoster decoded = CoopFleetRoster.decode(
                CoopFleetRoster.of(snapshot(member)).encode());

        assertEquals(List.of("WS 000", "odd|slot"),
                decoded.members().get(0).weaponGroups().get(0).slots());
    }

    // ---- hash -----------------------------------------------------------------------------------

    @Test
    void theGroupsMoveTheStructuralHash() {
        // The mirror rebuilds them only when it builds the member, so a regroup that did not move this
        // hash would reach an already-built mirror never.
        String none = CoopFleetSnapshot.computeFleetHash(List.of(member("m1", List.of())));
        String layout = CoopFleetSnapshot.computeFleetHash(List.of(member("m1", LAYOUT)));
        String merged = CoopFleetSnapshot.computeFleetHash(List.of(member("m1", List.of(
                new CoopFleetSnapshot.WeaponGroup("LINKED", true,
                        List.of("WS 000", "WS 001", "WS 002", "WS 003", "WS 004"))))));

        assertNotEquals(none, layout);
        assertNotEquals(layout, merged);
    }

    @Test
    void theSameGroupsInADifferentOrderHashDifferently() {
        // Two groups swapped is a different layout, unlike the hullmod list where order is arbitrary.
        List<CoopFleetSnapshot.WeaponGroup> swapped = List.of(LAYOUT.get(1), LAYOUT.get(0),
                LAYOUT.get(2));

        assertNotEquals(CoopFleetSnapshot.computeFleetHash(List.of(member("m1", LAYOUT))),
                CoopFleetSnapshot.computeFleetHash(List.of(member("m1", swapped))));
    }

    @Test
    void theCanonicalOrderSeparatesMembersThatDifferOnlyByGroups() {
        CoopFleetSnapshot.Member plain = member("m1", List.of());
        CoopFleetSnapshot.Member grouped = member("m1", LAYOUT);

        assertEquals(CoopFleetSnapshot.computeFleetHash(List.of(plain, grouped)),
                CoopFleetSnapshot.computeFleetHash(List.of(grouped, plain)));
    }

    // ---- sender ---------------------------------------------------------------------------------

    @Test
    void captureReadsTheVariantsGroupsInOrder() {
        // captureWeaponGroups is the one place the engine's own list is read, and it reports exactly
        // what it found: an empty group keeps its index, a null entry is skipped.
        List<WeaponGroupSpec> specs = new ArrayList<>();
        specs.add(spec(WeaponGroupType.LINKED, true, "WS 000", "WS 001"));
        specs.add(null);
        specs.add(spec(WeaponGroupType.ALTERNATING, false, "WS 002"));
        specs.add(spec(WeaponGroupType.LINKED, false));

        List<CoopFleetSnapshot.WeaponGroup> captured =
                CoopFleetSnapshotFactory.captureWeaponGroups(variantWithGroups(specs));

        assertEquals(3, captured.size());
        assertEquals("LINKED", captured.get(0).type());
        assertTrue(captured.get(0).autofire());
        assertEquals(List.of("WS 000", "WS 001"), captured.get(0).slots());
        assertEquals("ALTERNATING", captured.get(1).type());
        assertEquals(List.of(), captured.get(2).slots(), "an empty group is still a group");
    }

    @Test
    void aVariantThatCannotReportItsGroupsCapturesAsNone() {
        ShipVariantAPI broken = (ShipVariantAPI) Proxy.newProxyInstance(
                ShipVariantAPI.class.getClassLoader(), new Class<?>[] {ShipVariantAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getWeaponGroups" -> throw new IllegalStateException("no groups");
                    case "toString" -> "BrokenVariant";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });

        assertEquals(List.of(), CoopFleetSnapshotFactory.captureWeaponGroups(broken));
        assertEquals(List.of(), CoopFleetSnapshotFactory.captureWeaponGroups(null));
        assertEquals(List.of(),
                CoopFleetSnapshotFactory.captureWeaponGroups(variantWithGroups(List.of())));
    }

    @Test
    void theOlderConstructorsStillMeanNoFiringGroups() {
        // Every call site, fixture and recorded body that predates the field.
        CoopFleetSnapshot.Member preFit = new CoopFleetSnapshot.Member("m1", "wolf", "wolf_Assault",
                "Fang", "", 1f, 1f, "", "", "", false, 0, "", "");
        CoopFleetSnapshot.Member withFit = new CoopFleetSnapshot.Member("m1", "wolf", "wolf_Assault",
                "Fang", "", 1f, 1f, "", "", "", false, 0, "", "", List.of(weapon()), 1, 1);
        CoopFleetSnapshot.Member withHullMods = new CoopFleetSnapshot.Member("m1", "wolf",
                "wolf_Assault", "Fang", "", 1f, 1f, "", "", "", false, 0, "", "",
                List.of(weapon()), 1, 1, List.of("heavyarmor"));

        for (CoopFleetSnapshot.Member member : List.of(preFit, withFit, withHullMods)) {
            assertEquals(List.of(), member.weaponGroups());
            assertFalse(member.hasWeaponGroups());
        }
    }

    // ---- receiver -------------------------------------------------------------------------------

    @Test
    void theMirrorRebuildsTheOwnersGroupsIndexForIndex() {
        List<String> log = new ArrayList<>();
        RecordingVariant stock = new RecordingVariant(log, "stock");
        stock.mount("WS 000", "lightpd");
        stock.mount("WS 001", "lightpd");
        stock.mount("WS 002", "harpoon");
        stock.mount("WS 003", "harpoon");
        stock.mount("WS 004", "hellbore");
        // The stock variant's own layout: one merged group. That is the layout that is wrong.
        stock.groups.add(spec(WeaponGroupType.LINKED, true, "WS 000", "WS 001", "WS 002", "WS 003",
                "WS 004"));
        SettingsAPI settings = settings(RecordingVariant.proxy(stock), log);

        ShipVariantAPI built = CoopFleetMirror.buildFittedVariant(member("m1", LAYOUT),
                "conquest_Standard", settings, id -> true);

        assertNotNull(built);
        assertEquals(List.of("clone:groups:clear", "clone:group:LINKED", "clone:group:ALTERNATING",
                        "clone:group:ALTERNATING"),
                groupCalls(log), "the stock groups go first, then the owner's in order: " + log);
        List<CoopFleetSnapshot.WeaponGroup> onTheShip = readBack(built);
        assertEquals(LAYOUT, onTheShip);
        // Index 1 — the guest's group 2 — is the owner's ALTERNATING group, not the stock merged one.
        assertEquals("ALTERNATING", onTheShip.get(1).type());
        assertFalse(onTheShip.get(1).autofire());
        assertEquals(WeaponGroupType.ALTERNATING,
                RecordingVariant.of(built).groups.get(1).getType());
    }

    @Test
    void anUnknownSlotIsSkippedAndTheRestOfItsGroupSurvives() {
        List<String> log = new ArrayList<>();
        RecordingVariant stock = new RecordingVariant(log, "stock");
        stock.mount("WS 000", "lightpd");
        stock.mount("WS 001", "lightpd");
        SettingsAPI settings = settings(RecordingVariant.proxy(stock), log);

        ShipVariantAPI built = CoopFleetMirror.buildFittedVariant(member("m1", List.of(
                new CoopFleetSnapshot.WeaponGroup("LINKED", true,
                        List.of("WS 000", "WS 404", "WS 001")))), "wolf_Assault", settings,
                id -> true);

        assertNotNull(built);
        assertEquals(List.of("WS 000", "WS 001"), readBack(built).get(0).slots());
    }

    @Test
    void aGroupWithNoUsableSlotIsDroppedAndTheRestStillLand() {
        // An empty firing group is not representable: HullVariantSpec.addWeaponGroup silently drops a
        // spec with no slots, and the combat constructor skips every group that came out with no
        // weapons, so the engine's own numbering is the numbering of groups that hold weapons. Such a
        // group is dropped here too (and logged) rather than faked into the variant, which is the one
        // case where the indices below it can still differ from the owner's.
        List<String> log = new ArrayList<>();
        RecordingVariant stock = new RecordingVariant(log, "stock");
        stock.mount("WS 000", "lightpd");
        SettingsAPI settings = settings(RecordingVariant.proxy(stock), log);
        List<CoopFleetSnapshot.WeaponGroup> layout = List.of(
                new CoopFleetSnapshot.WeaponGroup("ALTERNATING", false, List.of("WS 900")),
                new CoopFleetSnapshot.WeaponGroup("LINKED", true, List.of("WS 000")));

        RecordingVariant built = RecordingVariant.of(CoopFleetMirror.buildFittedVariant(
                member("m1", layout), "wolf_Assault", settings, id -> true));

        assertEquals(1, built.groups.size(), "a group with no weapon here cannot exist in combat");
        assertEquals(WeaponGroupType.LINKED, built.groups.get(0).getType());
        assertEquals(List.of("WS 000"), built.groups.get(0).getSlots());
        assertEquals(1, CoopFleetMirror.applyWeaponGroups(RecordingVariant.proxy(stock),
                List.of(new CoopFleetSnapshot.WeaponGroup("LINKED", true, List.of("WS 000")),
                        new CoopFleetSnapshot.WeaponGroup("LINKED", true, List.of("WS 900")))),
                "the return value counts the groups actually written");
    }

    @Test
    void noGroupsOnTheWireLeavesTheStockGroupsAlone() {
        // The pre-R6.3 shape. autoGenerateWeaponGroups is deliberately not called either: the clone
        // already carries the engine's own answer for this variant.
        List<String> log = new ArrayList<>();
        RecordingVariant stock = new RecordingVariant(log, "stock");
        stock.mount("WS 000", "lightpd");
        stock.groups.add(spec(WeaponGroupType.LINKED, true, "WS 000"));
        SettingsAPI settings = settings(RecordingVariant.proxy(stock), log);

        ShipVariantAPI built = CoopFleetMirror.buildFittedVariant(member("m1", List.of()),
                "wolf_Assault", settings, id -> true);

        assertNotNull(built);
        assertEquals(List.of(), groupCalls(log), "the groups are not cleared: " + log);
        assertEquals(1, RecordingVariant.of(built).groups.size());
        assertTrue(log.stream().noneMatch(call -> call.contains("autoGenerate")));

        assertEquals(0, CoopFleetMirror.applyWeaponGroups(
                RecordingVariant.proxy(new RecordingVariant(log, "fresh")), List.of()));
        assertEquals(List.of(), groupCalls(log));
    }

    @Test
    void aReadOnlyGroupsListLeavesTheStockGroupsInPlace() {
        // A future build could hand out an unmodifiable view; a failed clear must cost the layout, not
        // the ship, and must not throw into the roster rebuild.
        List<WeaponGroupSpec> stock = new ArrayList<>(List.of(
                spec(WeaponGroupType.LINKED, true, "WS 000")));
        ShipVariantAPI variant = (ShipVariantAPI) Proxy.newProxyInstance(
                ShipVariantAPI.class.getClassLoader(), new Class<?>[] {ShipVariantAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getWeaponGroups" -> List.copyOf(stock);
                    case "getWeaponId" -> "WS 000".equals(args[0]) ? "lightpd" : null;
                    case "getHullSpec" -> null;
                    case "toString" -> "ReadOnlyVariant";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });

        assertEquals(0, CoopFleetMirror.applyWeaponGroups(variant, LAYOUT));
        assertEquals(1, stock.size(), "the stock group is untouched");
    }

    @Test
    void anUnknownTypeNameFallsBackToLinkedAndKeepsItsIndex() {
        List<String> log = new ArrayList<>();
        RecordingVariant stock = new RecordingVariant(log, "stock");
        stock.mount("WS 000", "lightpd");
        SettingsAPI settings = settings(RecordingVariant.proxy(stock), log);

        RecordingVariant built = RecordingVariant.of(CoopFleetMirror.buildFittedVariant(
                member("m1", List.of(
                        new CoopFleetSnapshot.WeaponGroup("SYNCHRONIZED", true, List.of("WS 000")),
                        new CoopFleetSnapshot.WeaponGroup("ALTERNATING", false, List.of("WS 000")))),
                "wolf_Assault", settings, id -> true));

        assertEquals(2, built.groups.size());
        assertEquals(WeaponGroupType.LINKED, built.groups.get(0).getType());
        assertEquals(WeaponGroupType.ALTERNATING, built.groups.get(1).getType(),
                "the group after the unknown one is not renumbered");
    }

    @Test
    void aBuiltInSlotCanJoinAGroup() {
        // getNonBuiltInWeaponSlots never captures built-ins, and vanilla's onslaught_Standard group 1
        // is the two built-in TPCs — so a slot the hull spec fills itself has to count as groupable.
        List<String> log = new ArrayList<>();
        RecordingVariant stock = new RecordingVariant(log, "stock");
        stock.builtIn.put("WS 000", "tpc");
        SettingsAPI settings = settings(RecordingVariant.proxy(stock), log);

        RecordingVariant built = RecordingVariant.of(CoopFleetMirror.buildFittedVariant(
                member("m1", List.of(new CoopFleetSnapshot.WeaponGroup("LINKED", true,
                        List.of("WS 000")))), "onslaught_Standard", settings, id -> true));

        assertEquals(List.of("WS 000"), readBack(built).get(0).slots());
    }

    // ---- the two Member rebuilders ---------------------------------------------------------------

    @Test
    void theRosterCacheRecombinationKeepsTheGroups() {
        // The 10 Hz tick is CR/hull only; a recombination that rebuilt the member without its groups
        // would strip them off every mirror at tick rate.
        CoopFleetSnapshot snapshot = snapshot(member("m1", LAYOUT));
        CoopRosterCache cache = new CoopRosterCache();
        cache.accept(CoopFleetRoster.of(snapshot));

        CoopFleetSnapshot composed = cache.compose(CoopFleetSnapshot.Tick.of(snapshot),
                "p1", "Ayo", 0L);

        assertEquals(LAYOUT, composed.members().get(0).weaponGroups());
        assertEquals(snapshot.fleetHash16(), composed.fleetHash16());
    }

    @Test
    void theInflationLatchReplaysTheGroupsOffTheLatchedShape() {
        CoopInflationLatch latch = new CoopInflationLatch();
        Object fleet = new Object();
        CoopFleetSnapshot.Member inflated = new CoopFleetSnapshot.Member("m1", "atlas_default_D",
                "atlas_default_D", "ISS Fang", "", 1f, 1f, "compromised_storage", "", "", false,
                0, "", "", List.of(weapon()), 12, 8, List.of("heavyarmor"), LAYOUT);
        CoopFleetSnapshot.Member deflated = new CoopFleetSnapshot.Member("m1", "atlas",
                "atlas_Standard", "ISS Fang", "", 1f, 1f);

        latch.reconcile(fleet, true, List.of(inflated));
        List<CoopFleetSnapshot.Member> replayed = latch.reconcile(fleet, false, List.of(deflated));

        assertEquals(LAYOUT, replayed.get(0).weaponGroups());
        assertEquals(List.of("heavyarmor"), replayed.get(0).hullModIds());
        assertEquals(CoopFleetSnapshot.computeFleetHash(List.of(inflated)),
                CoopFleetSnapshot.computeFleetHash(replayed));
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private static CoopFleetSnapshot.WeaponSlot weapon() {
        return new CoopFleetSnapshot.WeaponSlot("WS 000", "lightpd");
    }

    /** The same five fitted slots the layouts below refer to, so no group is filtered away. */
    private static List<CoopFleetSnapshot.WeaponSlot> fit() {
        List<CoopFleetSnapshot.WeaponSlot> weapons = new ArrayList<>();
        for (String slot : List.of("WS 000", "WS 001", "WS 002", "WS 003", "WS 004")) {
            weapons.add(new CoopFleetSnapshot.WeaponSlot(slot, "lightpd"));
        }
        return weapons;
    }

    /** {@link CoopFleetCodec#appendMember} writes to a builder; the tests want the string. */
    private static String appended(CoopFleetSnapshot.Member member) {
        StringBuilder out = new StringBuilder();
        CoopFleetCodec.appendMember(out, member);
        return out.toString();
    }

    private static CoopFleetSnapshot.Member member(String id,
                                                  List<CoopFleetSnapshot.WeaponGroup> groups) {
        return new CoopFleetSnapshot.Member(id, "conquest", "conquest_Standard", "ISS Fang",
                "Vela", 0.8f, 0.9f, "", "", "", false, 3, "aggressive", "helmsmanship:1",
                fit(), 4, 2, List.of("heavyarmor"), groups);
    }

    private static CoopFleetSnapshot snapshot(CoopFleetSnapshot.Member... members) {
        return CoopFleetSnapshot.create("p1", "Ayo", "loc", 1f, 2f, 3f, 4f, "player", true,
                new CoopSensorSync.Profile(300f, 0f, 0f, 1f, 200f), List.of(members), true, "", 0);
    }

    /** The calls that touched the firing groups, in order — what "the order was kept" is read from. */
    private static List<String> groupCalls(List<String> log) {
        List<String> calls = new ArrayList<>();
        for (String call : log) {
            if (call.contains(":groups:clear") || call.startsWith("clone:group:")) {
                calls.add(call);
            }
        }
        return calls;
    }

    /** The variant's groups as wire DTOs, i.e. what the receiver actually ended up holding. */
    private static List<CoopFleetSnapshot.WeaponGroup> readBack(ShipVariantAPI variant) {
        return readBack(RecordingVariant.of(variant));
    }

    private static List<CoopFleetSnapshot.WeaponGroup> readBack(RecordingVariant variant) {
        List<CoopFleetSnapshot.WeaponGroup> out = new ArrayList<>();
        for (WeaponGroupSpec spec : variant.groups) {
            out.add(new CoopFleetSnapshot.WeaponGroup(spec.getType().name(),
                    spec.isAutofireOnByDefault(), new ArrayList<>(spec.getSlots())));
        }
        return out;
    }

    private static WeaponGroupSpec spec(WeaponGroupType type, boolean autofire, String... slots) {
        WeaponGroupSpec spec = new WeaponGroupSpec(type);
        spec.setAutofireOnByDefault(autofire);
        for (String slot : slots) {
            spec.addSlot(slot);
        }
        return spec;
    }

    /** A live variant that reports exactly these groups. */
    private static ShipVariantAPI variantWithGroups(List<WeaponGroupSpec> specs) {
        return (ShipVariantAPI) Proxy.newProxyInstance(
                ShipVariantAPI.class.getClassLoader(), new Class<?>[] {ShipVariantAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getWeaponGroups" -> specs;
                    case "toString" -> "LiveVariant";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    /** Settings offering exactly one variant object. */
    private static SettingsAPI settings(ShipVariantAPI variant, List<String> log) {
        return (SettingsAPI) Proxy.newProxyInstance(
                SettingsAPI.class.getClassLoader(), new Class<?>[] {SettingsAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getVariant" -> variant;
                    case "toString" -> "GroupSettings";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    /**
     * A variant that owns real state: mounted weapons, its own firing-group list and the hull spec's
     * built-ins. {@code clone()} copies both the map and the specs, exactly as
     * {@code HullVariantSpec.clone()} does (a fresh {@code ArrayList} of {@code WeaponGroupSpec#clone}s)
     * and — like the engine — {@code addWeaponGroup} <em>drops</em> a spec with no slots. The group
     * list logs its own {@code clear()}, so "the stock layout went first" is observable.
     */
    private static final class RecordingVariant implements InvocationHandler {
        private final Map<String, String> weapons = new LinkedHashMap<>();
        private final Map<String, String> builtIn = new LinkedHashMap<>();
        private final List<String> log;
        private final String label;
        private final List<WeaponGroupSpec> groups;

        RecordingVariant(List<String> log, String label) {
            this.log = log;
            this.label = label;
            this.groups = new ArrayList<>() {
                @Override
                public void clear() {
                    log.add(label + ":groups:clear");
                    super.clear();
                }
            };
        }

        static ShipVariantAPI proxy(RecordingVariant handler) {
            return (ShipVariantAPI) Proxy.newProxyInstance(ShipVariantAPI.class.getClassLoader(),
                    new Class<?>[] {ShipVariantAPI.class}, handler);
        }

        static RecordingVariant of(ShipVariantAPI variant) {
            return (RecordingVariant) Proxy.getInvocationHandler(variant);
        }

        void mount(String slotId, String weaponId) {
            weapons.put(slotId, weaponId);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "getFittedWeaponSlots":
                    return new ArrayList<>(weapons.keySet());
                case "clearSlot":
                    log.add(label + ":clear:" + args[0]);
                    weapons.remove((String) args[0]);
                    return null;
                case "addWeapon":
                    log.add(label + ":weapon:" + args[0] + "=" + args[1]);
                    weapons.put((String) args[0], (String) args[1]);
                    return null;
                case "getWeaponId":
                    return weapons.get((String) args[0]);
                case "getHullSpec":
                    return builtIn.isEmpty() ? null : hull(builtIn);
                case "setNumFluxVents":
                case "setNumFluxCapacitors":
                case "setSource":
                    log.add(label + ":" + method.getName() + ":" + args[0]);
                    return null;
                case "hasHullMod":
                    return false;
                case "addMod":
                    log.add(label + ":addMod:" + args[0]);
                    return null;
                case "getWeaponGroups":
                    return groups;
                case "addWeaponGroup": {
                    WeaponGroupSpec spec = (WeaponGroupSpec) args[0];
                    log.add(label + ":group:" + spec.getType());
                    if (spec.getSlots().isEmpty()) {
                        // The engine's own behaviour (HullVariantSpec.addWeaponGroup), and the reason
                        // the mirror writes an empty group straight into the list instead.
                        return null;
                    }
                    groups.add(spec);
                    return null;
                }
                case "getGroup": {
                    int index = (Integer) args[0];
                    return index >= 0 && index < groups.size() ? groups.get(index) : null;
                }
                case "autoGenerateWeaponGroups":
                    log.add(label + ":autoGenerate");
                    return null;
                case "clone": {
                    RecordingVariant copy = new RecordingVariant(log, "clone");
                    copy.weapons.putAll(weapons);
                    copy.builtIn.putAll(builtIn);
                    for (WeaponGroupSpec spec : groups) {
                        copy.groups.add(spec.clone());
                    }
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

        private static ShipHullSpecAPI hull(Map<String, String> builtIn) {
            return (ShipHullSpecAPI) Proxy.newProxyInstance(
                    ShipHullSpecAPI.class.getClassLoader(), new Class<?>[] {ShipHullSpecAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getBuiltInWeapons" -> builtIn;
                        case "toString" -> "FakeHull";
                        default -> ProxyDefaults.defaultValue(method.getReturnType());
                    });
        }
    }
}
