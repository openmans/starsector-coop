package coop.sandbox;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * R11.2: copying a fit from one hull to another, as a pure remap.
 *
 * <p>Slot ids are per hull, so copying cannot be a field-for-field assignment on a different hull.
 * The rule is the outfitting screen's own: walk the target's mounts in hull order, and for each one
 * take the source's weapon from the same slot when it fits, otherwise the first unused source weapon
 * that fits; a weapon that fits nothing on the target is left behind. Hullmods survive only when the
 * target hull offers them (the catalog's list is already filtered by D/D-hull/civilian rules), and
 * wings survive only when the target has the same launch-bay id, which in practice means "the same
 * hull class". Vents and capacitors copy as they are.
 *
 * <p>Pure: the engine adapter supplies the slot and weapon tables.
 */
public final class CoopSandboxFitTransfer {

    private CoopSandboxFitTransfer() {
    }

    /** The same fit, re-expressed in the target hull's slots. Never null. */
    public static CoopSandboxFit remap(CoopSandboxFit source,
                                       List<CoopSandboxFitRules.Slot> sourceSlots,
                                       List<CoopSandboxFitRules.Slot> targetSlots,
                                       List<CoopSandboxFitRules.Weapon> weaponCatalog,
                                       List<CoopSandboxFitRules.Mod> targetMods) {
        CoopSandboxFit fit = source == null ? CoopSandboxFit.empty() : source;
        if (targetSlots == null || targetSlots.isEmpty()) {
            return CoopSandboxFit.empty();
        }
        Map<String, CoopSandboxFitRules.Weapon> byId = new LinkedHashMap<>();
        if (weaponCatalog != null) {
            for (CoopSandboxFitRules.Weapon weapon : weaponCatalog) {
                if (weapon != null && !weapon.weaponId().isEmpty()) {
                    byId.put(weapon.weaponId(), weapon);
                }
            }
        }
        Map<String, String> sourceBySlot = new LinkedHashMap<>();
        for (CoopSandboxFit.Fitted fitted : fit.weapons()) {
            if (fitted.isFitted()) {
                sourceBySlot.put(fitted.slotId(), fitted.weaponId());
            }
        }
        Set<String> used = new LinkedHashSet<>();
        List<CoopSandboxFit.Fitted> weapons = new ArrayList<>();
        List<CoopSandboxFit.Group> groups = new ArrayList<>();
        for (CoopSandboxFitRules.Slot target : targetSlots) {
            if (target == null || !target.isFittable()) {
                continue;
            }
            String sourceSlot = null;
            String taken = sourceBySlot.get(target.slotId());
            if (taken != null && !used.contains(taken) && fits(byId, target, taken)) {
                sourceSlot = target.slotId();
            } else {
                taken = null;
                for (Map.Entry<String, String> entry : sourceBySlot.entrySet()) {
                    if (!used.contains(entry.getValue()) && fits(byId, target, entry.getValue())) {
                        sourceSlot = entry.getKey();
                        taken = entry.getValue();
                        break;
                    }
                }
            }
            if (taken == null || sourceSlot == null) {
                continue;
            }
            used.add(taken);
            weapons.add(new CoopSandboxFit.Fitted(target.slotId(), taken));
            CoopSandboxFit.Group sourceGroup = fit.groupOf(sourceSlot);
            groups.add(new CoopSandboxFit.Group(target.slotId(), sourceGroup.group(),
                    sourceGroup.type(), sourceGroup.autofire()));
        }

        Set<String> offeredMods = new LinkedHashSet<>();
        Set<String> sModdable = new LinkedHashSet<>();
        if (targetMods != null) {
            for (CoopSandboxFitRules.Mod mod : targetMods) {
                if (mod != null && !mod.modId().isEmpty()) {
                    offeredMods.add(mod.modId());
                    if (mod.canSMod()) {
                        sModdable.add(mod.modId());
                    }
                }
            }
        }
        List<String> mods = new ArrayList<>();
        for (String mod : fit.hullMods()) {
            if (offeredMods.contains(mod)) {
                mods.add(mod);
            }
        }
        List<String> sMods = new ArrayList<>();
        for (String mod : fit.sMods()) {
            if (sModdable.contains(mod)) {
                sMods.add(mod);
            }
        }

        List<CoopSandboxFit.Wing> wings = new ArrayList<>();
        Set<String> targetBays = new LinkedHashSet<>();
        for (CoopSandboxFitRules.Slot target : targetSlots) {
            if (target != null && CoopSandboxWings.LAUNCH_BAY.equals(target.type())) {
                targetBays.add(target.slotId());
            }
        }
        for (CoopSandboxFit.Wing wing : fit.wings()) {
            if (targetBays.contains(wing.slotId())) {
                wings.add(wing);
            }
        }
        return new CoopSandboxFit(weapons, mods, sMods, fit.vents(), fit.caps(), groups, wings);
    }

    private static boolean fits(Map<String, CoopSandboxFitRules.Weapon> byId,
                               CoopSandboxFitRules.Slot slot, String weaponId) {
        CoopSandboxFitRules.Weapon weapon = byId.get(weaponId);
        return weapon != null && CoopSandboxFitRules.isCompatible(slot, weapon);
    }
}
