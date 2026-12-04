package coop.sandbox;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.characters.MutableCharacterStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.loading.FighterWingSpecAPI;
import com.fs.starfarer.api.loading.HullModSpecAPI;
import com.fs.starfarer.api.loading.VariantSource;
import com.fs.starfarer.api.loading.WeaponGroupSpec;
import com.fs.starfarer.api.loading.WeaponGroupType;
import com.fs.starfarer.api.loading.WeaponSlotAPI;
import com.fs.starfarer.api.loading.WeaponSpecAPI;
import coop.util.CoopLog;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * R11: the one place that reads the game's hull, variant, weapon and hullmod catalogs for the
 * sandbox.
 *
 * <p>Everything the pure panel needs is handed to it as records; this adapter is where those records
 * come from. It is also the only place that builds a fit into a real {@link ShipVariantAPI}, and it
 * builds it the one way the requirement asks for: a fresh variant with a <em>unique</em> id, an empty
 * hull as the base, and the fit applied on top. The unique id matters on the wire - the guest's
 * {@code buildSyncedMember} only applies the streamed weapons/mods when the variant id is unknown to
 * its own settings, which is exactly what makes a refit that removes a hullmod actually lose it on
 * the other machine instead of inheriting the stock variant's mods.
 *
 * <p>All engine reads are guarded: a missing settings object (a test JVM, a load in progress) yields
 * an empty catalog, never an exception into a combat frame.
 */
public final class CoopSandboxCatalog {

    /** Prefix of the picker's "empty hull" choice. */
    public static final String EMPTY_PREFIX = "sbx_empty_";
    /** Prefix of every variant this adapter builds; deliberately not a real variant id. */
    public static final String VARIANT_PREFIX = "sbx_fit_";

    private final Map<String, List<CoopSandboxVariants.Choice>> variantCache = new HashMap<>();
    private final Map<String, List<CoopSandboxFitRules.Slot>> slotCache = new HashMap<>();
    private final Map<String, List<CoopSandboxFitRules.Mod>> modCache = new HashMap<>();
    private final Map<String, List<CoopSandboxFitRules.Weapon>> weaponCache = new HashMap<>();
    private final Map<String, List<CoopSandboxWings.Bay>> bayCache = new HashMap<>();
    private final Map<String, List<CoopSandboxWings.Choice>> wingChoiceCache = new HashMap<>();
    private final Map<String, CoopSandboxFit> stockFitCache = new HashMap<>();
    private final Map<String, String> weaponNameCache = new HashMap<>();
    private final Map<String, CoopSandboxOpBudget> budgetCache = new HashMap<>();
    private final CoopSandboxSavedFits savedFits = new CoopSandboxSavedFits();
    private List<CoopSandboxHull> hullCache;
    private List<CoopSandboxFitRules.Weapon> allWeapons;
    private Set<String> emptyVariantIds;
    private long variantSeq;
    private boolean hullFailureLogged;

    // ---- hull picker ----------------------------------------------------------------------------

    /**
     * Every hull the game knows, once per process. A failure is logged once and yields the hulls
     * read so far (usually none), so a broken settings read cannot take the panel down.
     */
    public List<CoopSandboxHull> hulls() {
        List<CoopSandboxHull> cached = hullCache;
        if (cached != null) {
            return cached;
        }
        List<CoopSandboxHull> out = new ArrayList<>();
        try {
            SettingsAPI settings = Global.getSettings();
            SectorAPI sector = Global.getSector();
            if (settings == null) {
                hullCache = List.of();
                return hullCache;
            }
            for (ShipHullSpecAPI spec : settings.getAllShipHullSpecs()) {
                if (spec == null || spec.getHullId() == null || spec.getHullId().isBlank()) {
                    continue;
                }
                out.add(hullOf(spec, settings, sector));
            }
        } catch (RuntimeException | LinkageError ex) {
            if (!hullFailureLogged) {
                hullFailureLogged = true;
                CoopLog.warn(CoopSandboxCatalog.class,
                        "Coop sandbox: could not read the hull catalog", ex);
            }
        }
        out.sort(CoopSandboxHull::compare);
        hullCache = List.copyOf(out);
        return hullCache;
    }

    /** The hull choices for one filter, in size/name order. */
    public List<CoopSandboxHull> hulls(CoopSandboxFilters filter) {
        return (filter == null ? CoopSandboxFilters.any() : filter).apply(hulls());
    }

    private static CoopSandboxHull hullOf(ShipHullSpecAPI spec, SettingsAPI settings,
                                          SectorAPI sector) {
        Set<ShipHullSpecAPI.ShipTypeHints> hints = spec.getHints() == null
                ? Set.of() : new LinkedHashSet<>(spec.getHints());
        boolean station = hints.contains(ShipHullSpecAPI.ShipTypeHints.STATION);
        boolean module = hints.contains(ShipHullSpecAPI.ShipTypeHints.MODULE);
        boolean civilian = hints.contains(ShipHullSpecAPI.ShipTypeHints.CIVILIAN)
                || safeCivilian(spec);
        boolean fighter = spec.getHullSize() == ShipAPI.HullSize.FIGHTER;
        boolean hidden = hints.contains(ShipHullSpecAPI.ShipTypeHints.HIDE_IN_CODEX);
        int variants = 0;
        try {
            List<String> ids = settings.getHullIdToVariantListMap() == null ? null
                    : settings.getHullIdToVariantListMap().getList(spec.getHullId());
            variants = ids == null ? 0 : ids.size();
        } catch (RuntimeException | LinkageError ignored) {
        }
        return new CoopSandboxHull(spec.getHullId(), spec.getHullName(), spec.getDesignation(),
                CoopSandboxHull.Size.of(spec.getHullSize() == null ? "" : spec.getHullSize().name()),
                spec.getManufacturer(), spec.getFleetPoints(),
                spec.getTags() == null ? Set.of() : new LinkedHashSet<>(spec.getTags()),
                station, module, civilian, fighter, hidden, variants);
    }

    private static boolean safeCivilian(ShipHullSpecAPI spec) {
        try {
            return spec.isCivilianNonCarrier();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** A civilian hull takes {@code civOnly} hullmods; the hint and the spec both count. */
    private static boolean isCivilianHull(ShipHullSpecAPI spec) {
        if (spec == null) {
            return false;
        }
        if (safeCivilian(spec)) {
            return true;
        }
        try {
            return spec.getHints() != null
                    && spec.getHints().contains(ShipHullSpecAPI.ShipTypeHints.CIVILIAN);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    // ---- variants -------------------------------------------------------------------------------

    /** The stock + saved + empty choices for one hull, cached. */
    public List<CoopSandboxVariants.Choice> variants(String hullId) {
        String id = hullId == null ? "" : hullId.trim();
        if (id.isEmpty()) {
            return List.of();
        }
        List<CoopSandboxVariants.Choice> cached = variantCache.get(id);
        if (cached != null) {
            return cached;
        }
        List<String> defaults = new ArrayList<>();
        List<String> saved = new ArrayList<>();
        try {
            SettingsAPI settings = Global.getSettings();
            if (settings != null && settings.getHullIdToVariantListMap() != null) {
                List<String> ids = settings.getHullIdToVariantListMap().getList(id);
                if (ids != null) {
                    Set<String> empties = emptyVariantIds();
                    for (String variantId : ids) {
                        if (variantId != null && !variantId.isBlank()
                                && !empties.contains(variantId.trim())) {
                            defaults.add(variantId.trim());
                        }
                    }
                }
            }
            SectorAPI sector = Global.getSector();
            if (sector != null && sector.getAutofitVariants() != null) {
                List<ShipVariantAPI> variants = sector.getAutofitVariants().getTargetVariants(id);
                if (variants != null) {
                    for (ShipVariantAPI variant : variants) {
                        if (variant != null && variant.getHullVariantId() != null
                                && !variant.getHullVariantId().isBlank()) {
                            saved.add(variant.getHullVariantId().trim());
                        }
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSandboxCatalog.class, "Coop sandbox: could not read variants for "
                    + id, ex);
        }
        List<CoopSandboxVariants.Choice> out = CoopSandboxVariants.build(id, defaults, saved,
                EMPTY_PREFIX + id);
        List<CoopSandboxSavedFits.Saved> sandboxSaved = savedFits.list(id);
        if (!sandboxSaved.isEmpty()) {
            List<CoopSandboxVariants.Choice> merged = new ArrayList<>(out);
            int emptyAt = merged.size();
            for (int i = 0; i < merged.size(); i++) {
                if (merged.get(i).kind() == CoopSandboxVariants.Kind.EMPTY) {
                    emptyAt = i;
                    break;
                }
            }
            List<CoopSandboxVariants.Choice> own = new ArrayList<>();
            for (CoopSandboxSavedFits.Saved entry : sandboxSaved) {
                own.add(new CoopSandboxVariants.Choice(entry.id(), entry.label(),
                        CoopSandboxVariants.Kind.SAVED));
            }
            merged.addAll(emptyAt, own);
            out = merged;
        }
        variantCache.put(id, out);
        return out;
    }

    private Set<String> emptyVariantIds() {
        Set<String> cached = emptyVariantIds;
        if (cached != null) {
            return cached;
        }
        Set<String> out = new LinkedHashSet<>();
        try {
            SettingsAPI settings = Global.getSettings();
            SectorAPI sector = Global.getSector();
            if (settings != null && sector != null) {
                for (String id : sector.getAllEmptyVariantIds()) {
                    if (id != null && !id.isBlank()) {
                        out.add(id.trim());
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSandboxCatalog.class,
                    "Coop sandbox: could not read the empty-variant list", ex);
        }
        emptyVariantIds = out;
        return out;
    }

    /** True when this picker id means "the bare hull". */
    public static boolean isEmptyChoice(String variantId) {
        return variantId == null || variantId.isBlank() || variantId.startsWith(EMPTY_PREFIX);
    }

    // ---- fits -----------------------------------------------------------------------------------

    /**
     * Builds a fresh variant for one sandbox hull: the chosen stock variant (or an empty hull) as
     * the base, the fit applied on top, and a unique variant id so the client's projection also
     * starts from empty and applies exactly this fit. Never null when the hull exists; null when it
     * does not.
     */
    public ShipVariantAPI buildVariant(String hullId, String variantId, CoopSandboxFit fit) {
        String hull = hullId == null ? "" : hullId.trim();
        if (hull.isEmpty()) {
            return null;
        }
        CoopSandboxFit value = fit == null ? CoopSandboxFit.empty() : fit;
        if (value.isEmpty() && CoopSandboxSavedFits.isSavedId(variantId)) {
            CoopSandboxSavedFits.Saved saved = savedFits.find(hull, variantId);
            if (saved != null) {
                value = saved.fit();
            }
        }
        try {
            SettingsAPI settings = Global.getSettings();
            if (settings == null) {
                return null;
            }
            ShipHullSpecAPI spec = settings.getHullSpec(hull);
            if (spec == null) {
                return null;
            }
            ShipVariantAPI variant = null;
            if (!isEmptyChoice(variantId)) {
                try {
                    ShipVariantAPI stock = settings.getVariant(variantId.trim());
                    if (stock != null && stock.getHullSpec() != null
                            && hull.equals(stock.getHullSpec().getHullId())) {
                        variant = stock.clone();
                    }
                } catch (RuntimeException | LinkageError ex) {
                    CoopLog.info(CoopSandboxCatalog.class, "Coop sandbox: variant "
                            + variantId + " could not be loaded; using its empty hull");
                }
            }
            if (variant == null) {
                variant = settings.createEmptyVariant(EMPTY_PREFIX + hull, spec);
            }
            variant.setHullSpecAPI(spec);
            variant.setHullVariantId(VARIANT_PREFIX + hull + "_" + (++variantSeq));
            variant.setSource(VariantSource.REFIT);
            if (variant.getNonBuiltInWeaponSlots() != null) {
                for (String slot : new ArrayList<>(variant.getNonBuiltInWeaponSlots())) {
                    variant.clearSlot(slot);
                }
            }
            clearFittedMods(variant, spec);
            for (CoopSandboxFit.Fitted fitted : value.weapons()) {
                if (!fitted.isFitted()) {
                    continue;
                }
                try {
                    variant.addWeapon(fitted.slotId(), fitted.weaponId());
                } catch (RuntimeException | LinkageError ex) {
                    CoopLog.info(CoopSandboxCatalog.class, "Coop sandbox: weapon "
                            + fitted.weaponId() + " refused by slot " + fitted.slotId()
                            + "; the fit continues without it");
                }
            }
            for (String mod : value.hullMods()) {
                if (value.hasSMod(mod)) {
                    // An S-mod is the stronger install; adding the plain mod too would be a double
                    // install of the same hullmod.
                    continue;
                }
                try {
                    if (!variant.hasHullMod(mod)) {
                        variant.addMod(mod);
                    }
                } catch (RuntimeException | LinkageError ex) {
                    CoopLog.info(CoopSandboxCatalog.class,
                            "Coop sandbox: hullmod " + mod + " refused; the fit continues without it");
                }
            }
            for (String mod : value.sMods()) {
                try {
                    HullModSpecAPI modSpec = settings.getHullModSpec(mod);
                    if (modSpec != null && (modSpec.hasTag("dmod") || modSpec.hasTag("no_build_in")
                            || modSpec.hasTag("DO_can_not_add"))) {
                        CoopLog.info(CoopSandboxCatalog.class, "Coop sandbox: hullmod " + mod
                                + " cannot be built in; the fit continues without it");
                        continue;
                    }
                    variant.addPermaMod(mod, true);
                } catch (RuntimeException | LinkageError ex) {
                    CoopLog.info(CoopSandboxCatalog.class,
                            "Coop sandbox: S-mod " + mod + " refused; the fit continues without it");
                }
            }
            variant.setNumFluxVents(value.vents());
            variant.setNumFluxCapacitors(value.caps());
            applyWings(variant, value);
            applyWeaponGroups(variant, value);
            return variant;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSandboxCatalog.class,
                    "Coop sandbox: could not build a variant for " + hull, ex);
            return null;
        }
    }

    /**
     * What the fit spends against what the hull has. Both numbers come from the engine: the spent
     * total is {@code computeOPCost}, and the hull's total is that plus {@code getUnusedOP}, so the
     * pair cannot drift from the refit screen's arithmetic. Cached per hull + fit, because building
     * a variant just to add up its cost is not something a per-frame dialog should repeat.
     */
    public CoopSandboxOpBudget budget(String hullId, CoopSandboxFit fit) {
        String hull = hullId == null ? "" : hullId.trim();
        if (hull.isEmpty()) {
            return CoopSandboxOpBudget.unknown();
        }
        CoopSandboxFit value = fit == null ? CoopSandboxFit.empty() : fit;
        String key = hull + "|" + value.hashCode();
        CoopSandboxOpBudget cached = budgetCache.get(key);
        if (cached != null) {
            return cached;
        }
        CoopSandboxOpBudget out = CoopSandboxOpBudget.unknown();
        try {
            SectorAPI sector = Global.getSector();
            MutableCharacterStatsAPI stats = sector == null ? null : sector.getPlayerStats();
            if (stats != null) {
                ShipVariantAPI variant = buildVariant(hull, "", value);
                if (variant != null) {
                    int used = variant.computeOPCost(stats);
                    int available = used + variant.getUnusedOP(stats);
                    out = CoopSandboxOpBudget.of(used, available);
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.info(CoopSandboxCatalog.class,
                    "Coop sandbox: could not compute the OP budget of " + hull);
        }
        if (budgetCache.size() > 96) {
            budgetCache.clear();
        }
        budgetCache.put(key, out);
        return out;
    }

    /** The fit a live variant currently has, as the panel edits it. Never null. */
    public CoopSandboxFit fitOf(ShipVariantAPI variant) {
        if (variant == null) {
            return CoopSandboxFit.empty();
        }
        try {
            List<CoopSandboxFit.Fitted> weapons = new ArrayList<>();
            if (variant.getFittedWeaponSlots() != null) {
                for (String slot : variant.getFittedWeaponSlots()) {
                    String weapon = variant.getWeaponId(slot);
                    if (slot != null && !slot.isBlank() && weapon != null && !weapon.isBlank()) {
                        weapons.add(new CoopSandboxFit.Fitted(slot, weapon));
                    }
                }
            }
            List<String> sMods = variant.getSMods() == null ? List.of()
                    : new ArrayList<>(variant.getSMods());
            List<String> mods = new ArrayList<>();
            Set<String> builtIn = builtInMods(variant);
            if (variant.getHullMods() != null) {
                for (String mod : variant.getHullMods()) {
                    if (mod != null && !mod.isBlank() && !builtIn.contains(mod)
                            && !sMods.contains(mod)) {
                        mods.add(mod);
                    }
                }
            }
            return new CoopSandboxFit(weapons, mods, sMods, variant.getNumFluxVents(),
                    variant.getNumFluxCapacitors(), captureWeaponGroups(variant),
                    captureWings(variant));
        } catch (RuntimeException | LinkageError ex) {
            return CoopSandboxFit.empty();
        }
    }

    /** The hull's own built-in mods, which a fit never removes and never lists as a choice. */
    static Set<String> builtInMods(ShipVariantAPI variant) {
        Set<String> out = new LinkedHashSet<>();
        try {
            ShipHullSpecAPI spec = variant == null ? null : variant.getHullSpec();
            if (spec != null && spec.getBuiltInMods() != null) {
                for (String mod : spec.getBuiltInMods()) {
                    if (mod != null && !mod.isBlank()) {
                        out.add(mod.trim());
                    }
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        return out;
    }

    /**
     * Removes every hullmod the fit is allowed to choose, D-mods included, plus the suppressed list.
     * A D-hull rebuilt through this path therefore loses its damaged mods when the player unchecks
     * them instead of inheriting them from the stock variant, which is the bug this closes.
     */
    static void clearFittedMods(ShipVariantAPI variant, ShipHullSpecAPI spec) {
        Set<String> builtIn = new LinkedHashSet<>();
        if (spec != null && spec.getBuiltInMods() != null) {
            for (String mod : spec.getBuiltInMods()) {
                if (mod != null && !mod.isBlank()) {
                    builtIn.add(mod.trim());
                }
            }
        }
        if (variant.getHullMods() != null) {
            for (String mod : new ArrayList<>(variant.getHullMods())) {
                if (mod != null && !mod.isBlank() && !builtIn.contains(mod)) {
                    try {
                        variant.removeMod(mod);
                    } catch (RuntimeException | LinkageError ex) {
                        CoopLog.info(CoopSandboxCatalog.class,
                                "Coop sandbox: hullmod " + mod + " would not come off");
                    }
                }
            }
        }
        try {
            variant.clearSuppressedMods();
        } catch (RuntimeException | LinkageError ignored) {
        }
        variant.clearPermaMods();
    }

    /**
     * The variant's firing groups as slot assignments, so opening the dialog on a stock variant keeps
     * its layout instead of silently flattening it to group 1 on the next refit. Group numbers are
     * 1-based here because the cockpit keys are.
     */
    static List<CoopSandboxFit.Group> captureWeaponGroups(ShipVariantAPI variant) {
        List<CoopSandboxFit.Group> out = new ArrayList<>();
        try {
            List<WeaponGroupSpec> specs = variant == null ? null : variant.getWeaponGroups();
            if (specs == null) {
                return out;
            }
            for (int index = 0; index < specs.size(); index++) {
                WeaponGroupSpec spec = specs.get(index);
                if (spec == null || spec.getSlots() == null) {
                    continue;
                }
                String type = spec.getType() == WeaponGroupType.ALTERNATING
                        ? CoopSandboxFit.Group.ALTERNATING : CoopSandboxFit.Group.LINKED;
                for (String slot : spec.getSlots()) {
                    if (slot != null && !slot.isBlank()) {
                        out.add(new CoopSandboxFit.Group(slot, index + 1, type,
                                spec.isAutofireOnByDefault()));
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.info(CoopSandboxCatalog.class,
                    "Coop sandbox: could not read the variant's weapon groups");
        }
        return out;
    }

    /**
     * The variant's wings as bay assignments. The engine order of {@code getWings()} matches
     * {@code getLaunchBaysSlotIds()}; pairing them here is what lets a refit re-create the same wing
     * in the same bay instead of losing it. Never null.
     */
    static List<CoopSandboxFit.Wing> captureWings(ShipVariantAPI variant) {
        List<CoopSandboxFit.Wing> out = new ArrayList<>();
        try {
            List<String> bayIds = variant == null ? null : variant.getLaunchBaysSlotIds();
            List<String> wingIds = variant == null ? null : variant.getWings();
            if (bayIds == null || wingIds == null) {
                return out;
            }
            int count = Math.min(bayIds.size(), wingIds.size());
            for (int index = 0; index < count; index++) {
                String bay = bayIds.get(index);
                String wing = wingIds.get(index);
                if (bay != null && !bay.isBlank() && wing != null && !wing.isBlank()) {
                    out.add(new CoopSandboxFit.Wing(bay, wing));
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.info(CoopSandboxCatalog.class,
                    "Coop sandbox: could not read the variant's fighter wings");
        }
        return out;
    }

    /**
     * Puts the fit's wings into the variant's bays. Every launch bay is written explicitly, so a bay
     * the fit leaves empty really is empty after a refit and cannot inherit a stock wing; the cabin
     * a hull builds in itself is untouched because {@code getLaunchBaysSlotIds} only lists real bays.
     */
    static void applyWings(ShipVariantAPI variant, CoopSandboxFit fit) {
        if (variant == null) {
            return;
        }
        try {
            List<String> bayIds = variant.getLaunchBaysSlotIds();
            if (bayIds == null || bayIds.isEmpty()) {
                return;
            }
            for (int index = 0; index < bayIds.size(); index++) {
                String bay = bayIds.get(index);
                String wingId = fit == null ? "" : fit.wingOf(bay);
                try {
                    variant.setWingId(index, wingId.isEmpty() ? null : wingId);
                } catch (RuntimeException | LinkageError ex) {
                    // A variant that insists on a string still gets "empty", not a stale wing.
                    variant.setWingId(index, wingId);
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSandboxCatalog.class,
                    "Coop sandbox: could not apply the fit's fighter wings", ex);
        }
    }

    /**
     * Rebuilds the variant's firing groups from the fit. The plan is dense from group 1 to the
     * highest group used, empty groups included, so the cockpit's key N always means the dialog's
     * group N. A variant whose groups the engine refuses falls back to autogeneration rather than
     * shipping no groups at all.
     */
    static void applyWeaponGroups(ShipVariantAPI variant, CoopSandboxFit fit) {
        if (variant == null) {
            return;
        }
        try {
            List<String> fitted = new ArrayList<>();
            if (variant.getFittedWeaponSlots() != null) {
                for (String slot : variant.getFittedWeaponSlots()) {
                    if (slot != null && !slot.isBlank()) {
                        fitted.add(slot);
                    }
                }
            }
            List<CoopSandboxWeaponGroups.Plan> plan = CoopSandboxWeaponGroups.build(fitted,
                    fit == null ? List.of() : fit.groups());
            List<WeaponGroupSpec> live = variant.getWeaponGroups();
            if (plan.isEmpty() || live == null) {
                variant.autoGenerateWeaponGroups();
                return;
            }
            live.clear();
            int nonEmpty = 0;
            for (CoopSandboxWeaponGroups.Plan group : plan) {
                WeaponGroupSpec spec = new WeaponGroupSpec(group.alternating()
                        ? WeaponGroupType.ALTERNATING : WeaponGroupType.LINKED);
                spec.setAutofireOnByDefault(group.autofire());
                for (String slot : group.slots()) {
                    if (variant.getWeaponId(slot) != null) {
                        spec.addSlot(slot);
                    }
                }
                if (!spec.getSlots().isEmpty()) {
                    nonEmpty++;
                }
                variant.addWeaponGroup(spec);
            }
            if (nonEmpty == 0) {
                live.clear();
                variant.autoGenerateWeaponGroups();
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSandboxCatalog.class,
                    "Coop sandbox: could not apply the fit's weapon groups; autogenerating", ex);
            try {
                variant.autoGenerateWeaponGroups();
            } catch (RuntimeException | LinkageError ignored) {
            }
        }
    }

    // ---- saved fits -----------------------------------------------------------------------------

    /** The session's saved fits, shared with the panel's variant list. */
    public CoopSandboxSavedFits savedFits() {
        return savedFits;
    }

    /** True when the picker id names a fit saved in this sandbox, not a stock variant. */
    public boolean isSavedChoice(String variantId) {
        return CoopSandboxSavedFits.isSavedId(variantId);
    }

    /**
     * Saves a fit under the hull and drops that hull's cached picker list, so the next frame's
     * variant list already contains the new row. Returns null when the hull is blank.
     */
    public CoopSandboxSavedFits.Saved saveFit(String hullId, String name, CoopSandboxFit fit) {
        CoopSandboxSavedFits.Saved saved = savedFits.save(hullId, name, fit);
        if (saved != null) {
            variantCache.remove(saved.hullId());
        }
        return saved;
    }

    /** The fit behind a saved picker id, or null. */
    public CoopSandboxFit savedFit(String hullId, String variantId) {
        CoopSandboxSavedFits.Saved saved = savedFits.find(hullId, variantId);
        return saved == null ? null : saved.fit();
    }

    /** The fit a picker id stands for: a saved fit, or the named stock variant. Never null. */
    public CoopSandboxFit fitForChoice(String hullId, String variantId) {
        CoopSandboxFit saved = savedFit(hullId, variantId);
        return saved != null ? saved : stockFit(hullId, variantId);
    }

    /** The fit of the hull's first stock variant, which is what "reset to stock" restores. */
    public CoopSandboxFit defaultStockFit(String hullId) {
        String hull = hullId == null ? "" : hullId.trim();
        if (hull.isEmpty()) {
            return CoopSandboxFit.empty();
        }
        for (CoopSandboxVariants.Choice choice : variants(hull)) {
            if (choice.kind() == CoopSandboxVariants.Kind.DEFAULT) {
                return stockFit(hull, choice.variantId());
            }
        }
        return CoopSandboxFit.empty();
    }

    /** The fit of a named stock variant, or empty when it cannot be read. Cached. */
    public CoopSandboxFit stockFit(String hullId, String variantId) {
        String key = (hullId == null ? "" : hullId.trim()) + "|"
                + (variantId == null ? "" : variantId.trim());
        CoopSandboxFit cached = stockFitCache.get(key);
        if (cached != null) {
            return cached;
        }
        CoopSandboxFit fit = CoopSandboxFit.empty();
        try {
            if (!isEmptyChoice(variantId) && Global.getSettings() != null) {
                ShipVariantAPI variant = Global.getSettings().getVariant(variantId.trim());
                if (variant != null) {
                    fit = fitOf(variant);
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        stockFitCache.put(key, fit);
        return fit;
    }

    // ---- fit dialog metadata --------------------------------------------------------------------

    /** Every mount of a hull, fittable or not; the dialog filters. Never null. */
    public List<CoopSandboxFitRules.Slot> slots(String hullId) {
        String id = hullId == null ? "" : hullId.trim();
        if (id.isEmpty()) {
            return List.of();
        }
        List<CoopSandboxFitRules.Slot> cached = slotCache.get(id);
        if (cached != null) {
            return cached;
        }
        List<CoopSandboxFitRules.Slot> out = new ArrayList<>();
        try {
            SettingsAPI settings = Global.getSettings();
            ShipHullSpecAPI spec = settings == null ? null : settings.getHullSpec(id);
            if (spec != null && spec.getAllWeaponSlotsCopy() != null) {
                for (WeaponSlotAPI slot : spec.getAllWeaponSlotsCopy()) {
                    if (slot == null || slot.getId() == null) {
                        continue;
                    }
                    out.add(new CoopSandboxFitRules.Slot(slot.getId(),
                            slot.getSlotSize() == null ? "" : slot.getSlotSize().name(),
                            slot.getWeaponType() == null ? "" : slot.getWeaponType().name(),
                            slot.isBuiltIn(), slot.isDecorative(), slot.isSystemSlot(),
                            slot.isHidden()));
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSandboxCatalog.class,
                    "Coop sandbox: could not read the mounts of " + id, ex);
        }
        slotCache.put(id, out);
        return out;
    }

    /** The weapons that fit one mount, larger first. Never null. */
    public List<CoopSandboxFitRules.Weapon> weapons(String hullId, String slotId) {
        String hull = hullId == null ? "" : hullId.trim();
        String slot = slotId == null ? "" : slotId.trim();
        String key = hull + "|" + slot;
        List<CoopSandboxFitRules.Weapon> cached = weaponCache.get(key);
        if (cached != null) {
            return cached;
        }
        List<CoopSandboxFitRules.Weapon> out = new ArrayList<>();
        try {
            SettingsAPI settings = Global.getSettings();
            ShipHullSpecAPI spec = settings == null ? null : settings.getHullSpec(hull);
            WeaponSlotAPI slotApi = spec == null ? null : spec.getWeaponSlotAPI(slot);
            if (slotApi != null) {
                List<CoopSandboxFitRules.Weapon> all = allWeapons();
                for (CoopSandboxFitRules.Weapon weapon : all) {
                    if (!CoopSandboxFitRules.isCompatible(pureSlot(slotApi), weapon)) {
                        continue;
                    }
                    WeaponSpecAPI weaponSpec = settings.getWeaponSpec(weapon.weaponId());
                    boolean engineAccepts;
                    try {
                        engineAccepts = weaponSpec != null && slotApi.weaponFits(weaponSpec);
                    } catch (RuntimeException | LinkageError ex) {
                        engineAccepts = true; // the pure rule already said yes
                    }
                    if (engineAccepts) {
                        out.add(weapon);
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSandboxCatalog.class,
                    "Coop sandbox: could not read weapons for " + hull + "/" + slot, ex);
        }
        weaponCache.put(key, out);
        return out;
    }

    /** Every weapon a fit may choose, by name; the fit dialog and the cross-hull copy share it. */
    public List<CoopSandboxFitRules.Weapon> allWeapons() {
        List<CoopSandboxFitRules.Weapon> cached = allWeapons;
        if (cached != null) {
            return cached;
        }
        List<CoopSandboxFitRules.Weapon> out = new ArrayList<>();
        try {
            SettingsAPI settings = Global.getSettings();
            if (settings != null) {
                for (WeaponSpecAPI spec : settings.getActuallyAllWeaponSpecs()) {
                    if (spec == null || spec.getWeaponId() == null
                            || spec.getWeaponId().isBlank()) {
                        continue;
                    }
                    CoopSandboxFitRules.Weapon weapon = new CoopSandboxFitRules.Weapon(
                            spec.getWeaponId(), spec.getWeaponName(),
                            spec.getSize() == null ? "" : spec.getSize().name(),
                            spec.getType() == null ? "" : spec.getType().name(), 0, false,
                            spec.getTags() == null ? Set.of()
                                    : new LinkedHashSet<>(spec.getTags()));
                    if (weapon.isFittable()) {
                        out.add(weapon);
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSandboxCatalog.class,
                    "Coop sandbox: could not read the weapon catalog", ex);
        }
        out.sort((left, right) -> left.name().compareToIgnoreCase(right.name()));
        allWeapons = List.copyOf(out);
        return allWeapons;
    }

    private static CoopSandboxFitRules.Slot pureSlot(WeaponSlotAPI slot) {
        return new CoopSandboxFitRules.Slot(slot.getId(),
                slot.getSlotSize() == null ? "" : slot.getSlotSize().name(),
                slot.getWeaponType() == null ? "" : slot.getWeaponType().name(),
                slot.isBuiltIn(), slot.isDecorative(), slot.isSystemSlot(), slot.isHidden());
    }

    /** The hullmods the fit dialog may toggle for a hull, by name. Never null. */
    public List<CoopSandboxFitRules.Mod> mods(String hullId) {
        String id = hullId == null ? "" : hullId.trim();
        if (id.isEmpty()) {
            return List.of();
        }
        List<CoopSandboxFitRules.Mod> cached = modCache.get(id);
        if (cached != null) {
            return cached;
        }
        List<CoopSandboxFitRules.Mod> out = new ArrayList<>();
        try {
            SettingsAPI settings = Global.getSettings();
            ShipHullSpecAPI spec = settings == null ? null : settings.getHullSpec(id);
            if (spec != null && settings.getAllHullModSpecs() != null) {
                boolean dHull = spec.isDHull();
                boolean civHull = isCivilianHull(spec);
                Set<String> builtIn = new LinkedHashSet<>();
                if (spec.getBuiltInMods() != null) {
                    for (String mod : spec.getBuiltInMods()) {
                        if (mod != null) {
                            builtIn.add(mod.trim());
                        }
                    }
                }
                for (HullModSpecAPI mod : settings.getAllHullModSpecs()) {
                    if (mod == null || mod.getId() == null || mod.getId().isBlank()
                            || builtIn.contains(mod.getId())) {
                        continue;
                    }
                    Set<String> tags = mod.getTags() == null ? Set.of() : mod.getTags();
                    int cost = 0;
                    try {
                        cost = spec.getHullSize() == null ? 0 : mod.getCostFor(spec.getHullSize());
                    } catch (RuntimeException | LinkageError ignored) {
                    }
                    CoopSandboxFitRules.Mod value = new CoopSandboxFitRules.Mod(mod.getId(),
                            mod.getDisplayName(), mod.isHidden(), mod.isHiddenEverywhere(),
                            tags.contains("dmod"), cost, tags.contains("no_build_in"),
                            tags.contains("DO_can_not_add"), tags.contains("civOnly"));
                    if (value.selectable(dHull, civHull, false)) {
                        out.add(value);
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSandboxCatalog.class,
                    "Coop sandbox: could not read hullmods for " + id, ex);
        }
        out.sort((left, right) -> left.name().compareToIgnoreCase(right.name()));
        modCache.put(id, out);
        return out;
    }

    // ---- fighter wings --------------------------------------------------------------------------

    /** Every launch bay of a hull, in hull order. Never null. */
    public List<CoopSandboxWings.Bay> bays(String hullId) {
        String id = hullId == null ? "" : hullId.trim();
        if (id.isEmpty()) {
            return List.of();
        }
        List<CoopSandboxWings.Bay> cached = bayCache.get(id);
        if (cached != null) {
            return cached;
        }
        List<CoopSandboxWings.Bay> out = new ArrayList<>();
        for (CoopSandboxFitRules.Slot slot : slots(id)) {
            if (!CoopSandboxWings.LAUNCH_BAY.equals(slot.type()) || slot.builtIn()
                    || slot.decorative() || slot.system()) {
                continue;
            }
            out.add(new CoopSandboxWings.Bay(slot.slotId(), slot.size(), slot.type()));
        }
        bayCache.put(id, List.copyOf(out));
        return bayCache.get(id);
    }

    /** The wings the dialog may offer for one bay, by name. Never null. */
    public List<CoopSandboxWings.Choice> wings(String hullId, String baySlotId) {
        String hull = hullId == null ? "" : hullId.trim();
        String bayId = baySlotId == null ? "" : baySlotId.trim();
        String key = hull + "|" + bayId;
        List<CoopSandboxWings.Choice> cached = wingChoiceCache.get(key);
        if (cached != null) {
            return cached;
        }
        List<CoopSandboxWings.Choice> all = new ArrayList<>();
        try {
            SettingsAPI settings = Global.getSettings();
            if (settings != null && settings.getAllFighterWingSpecs() != null) {
                for (FighterWingSpecAPI spec : settings.getAllFighterWingSpecs()) {
                    if (spec == null || spec.getId() == null || spec.getId().isBlank()) {
                        continue;
                    }
                    String size = "";
                    try {
                        ShipVariantAPI variant = spec.getVariant();
                        if (variant != null && variant.getHullSize() != null) {
                            size = variant.getHullSize().name();
                        }
                    } catch (RuntimeException | LinkageError ignored) {
                    }
                    boolean hidden = false;
                    try {
                        hidden = spec.hasTag("hide_in_codex");
                    } catch (RuntimeException | LinkageError ignored) {
                    }
                    all.add(new CoopSandboxWings.Choice(spec.getId(), spec.getWingName(),
                            spec.getRoleDesc(), size, hidden));
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSandboxCatalog.class,
                    "Coop sandbox: could not read the fighter wing catalog", ex);
        }
        CoopSandboxWings.Bay bay = null;
        for (CoopSandboxWings.Bay candidate : bays(hull)) {
            if (candidate.slotId().equals(bayId)) {
                bay = candidate;
                break;
            }
        }
        List<CoopSandboxWings.Choice> out = CoopSandboxWings.compatible(bay, all);
        wingChoiceCache.put(key, out);
        return out;
    }

    /** A wing's display name, or its id when the catalog cannot name it. */
    public String wingName(String wingId) {
        String id = wingId == null ? "" : wingId.trim();
        if (id.isEmpty()) {
            return "";
        }
        try {
            SettingsAPI settings = Global.getSettings();
            FighterWingSpecAPI spec = settings == null ? null : settings.getFighterWingSpec(id);
            if (spec != null && spec.getWingName() != null && !spec.getWingName().isBlank()) {
                return spec.getWingName();
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        return id;
    }

    /**
     * Drops hullmods the engine itself refuses on this live hull, using its own
     * {@code HullModEffect.isApplicableToShip} and the tag rules a fit cannot override. A refused
     * mod is reported through {@code refusedOut} so the authority can say so in the feed instead of
     * silently building a different ship than the dialog showed.
     *
     * <p>The live hull is the only place the engine's mutual-exclusion code can be asked: it needs a
     * {@code ShipAPI}, which does not exist until the hull does.
     */
    public CoopSandboxFit sanitizeHullMods(ShipAPI ship, CoopSandboxFit fit,
                                           List<String> refusedOut) {
        if (fit == null) {
            return CoopSandboxFit.empty();
        }
        List<String> mods = new ArrayList<>();
        Set<String> sMods = new LinkedHashSet<>(fit.sMods());
        SettingsAPI settings = null;
        try {
            settings = Global.getSettings();
        } catch (RuntimeException | LinkageError ignored) {
        }
        for (String mod : fit.hullMods()) {
            if (!addable(ship, settings, mod, false)) {
                refusedOut.add(mod);
            } else {
                mods.add(mod);
            }
        }
        List<String> builtIn = new ArrayList<>();
        for (String mod : sMods) {
            if (!addable(ship, settings, mod, true)) {
                refusedOut.add(mod);
            } else {
                builtIn.add(mod);
            }
        }
        if (mods.size() == fit.hullMods().size() && builtIn.size() == sMods.size()) {
            return fit;
        }
        return new CoopSandboxFit(fit.weapons(), mods, builtIn, fit.vents(), fit.caps(),
                fit.groups(), fit.wings());
    }

    private static boolean addable(ShipAPI ship, SettingsAPI settings, String modId,
                                   boolean forSMod) {
        String id = modId == null ? "" : modId.trim();
        if (id.isEmpty()) {
            return false;
        }
        try {
            HullModSpecAPI spec = settings == null ? null : settings.getHullModSpec(id);
            if (spec == null) {
                // A mod this build does not know may still be a live mod's hullmod; keep it, the
                // engine will decide.
                return true;
            }
            Set<String> tags = spec.getTags() == null ? Set.of() : spec.getTags();
            if (tags.contains("DO_can_not_add")) {
                return false;
            }
            if (forSMod && (tags.contains("dmod") || tags.contains("no_build_in"))) {
                return false;
            }
            if (ship != null && spec.getEffect() != null) {
                return spec.getEffect().isApplicableToShip(ship);
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        return true;
    }

    /** A weapon's display name, or its id when the catalog cannot name it. Cached. */
    public String weaponName(String weaponId) {
        String id = weaponId == null ? "" : weaponId.trim();
        if (id.isEmpty()) {
            return "";
        }
        String cached = weaponNameCache.get(id);
        if (cached != null) {
            return cached;
        }
        String name = id;
        try {
            SettingsAPI settings = Global.getSettings();
            WeaponSpecAPI spec = settings == null ? null : settings.getWeaponSpec(id);
            if (spec != null && spec.getWeaponName() != null && !spec.getWeaponName().isBlank()) {
                name = spec.getWeaponName();
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        weaponNameCache.put(id, name);
        return name;
    }

    /** Clears the per-session caches; a game load changes the variant catalog under a pump. */
    public void resetCaches() {
        variantCache.clear();
        slotCache.clear();
        modCache.clear();
        weaponCache.clear();
        bayCache.clear();
        wingChoiceCache.clear();
        stockFitCache.clear();
        budgetCache.clear();
        weaponNameCache.clear();
        hullCache = null;
        allWeapons = null;
        emptyVariantIds = null;
    }

    /** The slot's size/type names, for a label; kept here so the pure row does not parse them. */
    public static String slotLabel(CoopSandboxFitRules.Slot slot) {
        if (slot == null) {
            return "";
        }
        return slot.slotId() + " [" + slot.describe() + "]";
    }

    /** The engine's hull-size order as a lower-case word, for diagnostics. */
    public static String sizeName(CoopSandboxHull.Size size) {
        return size == null ? "other" : size.name().toLowerCase(Locale.ROOT);
    }
}
