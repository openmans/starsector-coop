package coop.sandbox;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * R11: the fit a sandbox player edits, as data - and the wire form it travels in.
 *
 * <p>The fit dialog does not mutate a live {@code ShipVariantAPI}. It edits this record, and the
 * engine adapter builds a fresh variant from it, because the requirement is exactly that: a refit is
 * a clone of the variant plus a re-created hull, so the engine re-applies hullmods instead of
 * ignoring a mutated one. Keeping the edit as an immutable value also makes "the same fit on both
 * machines" checkable without a battle.
 *
 * <p>Normalisation is deliberate and total: blank ids are dropped, two entries for one slot collapse
 * to the last one (the player's newest choice wins), vents/capacitors are clamped, and every list is
 * an immutable copy. A fit that came off the wire therefore cannot carry a duplicate slot into
 * {@code ShipVariantAPI.addWeapon}.
 *
 * <p>Wire form is one field, no newlines: {@code W:slot=weapon;...~M:mod,mod~S:smod~V:12~C:34}.
 * Empty sections are omitted; a missing section is an empty value. {@code ~}, {@code :}, {@code ;},
 * {@code =} and {@code ,} are not legal characters in slot, weapon or hullmod ids, so the encoding
 * needs no escaping inside the fit itself.
 */
public record CoopSandboxFit(List<Fitted> weapons, List<String> hullMods, List<String> sMods,
                             int vents, int caps) {

    /** One weapon in one slot. An empty {@code weaponId} means the slot is cleared. */
    public record Fitted(String slotId, String weaponId) {

        public Fitted {
            slotId = slotId == null ? "" : slotId.trim();
            weaponId = weaponId == null ? "" : weaponId.trim();
        }

        public boolean isFitted() {
            return !slotId.isEmpty() && !weaponId.isEmpty();
        }
    }

    public CoopSandboxFit {
        Map<String, String> bySlot = new LinkedHashMap<>();
        if (weapons != null) {
            for (Fitted fitted : weapons) {
                if (fitted != null && !fitted.slotId().isEmpty()) {
                    bySlot.put(fitted.slotId(), fitted.weaponId());
                }
            }
        }
        List<Fitted> normalised = new ArrayList<>(bySlot.size());
        for (Map.Entry<String, String> entry : bySlot.entrySet()) {
            normalised.add(new Fitted(entry.getKey(), entry.getValue()));
        }
        weapons = List.copyOf(normalised);
        hullMods = normaliseIds(hullMods);
        sMods = normaliseIds(sMods);
        vents = CoopSandboxFitRules.clampVents(vents);
        caps = CoopSandboxFitRules.clampCaps(caps);
    }

    /** A fit with no weapons and no mods, which is the empty hull the picker offers. */
    public static CoopSandboxFit empty() {
        return new CoopSandboxFit(List.of(), List.of(), List.of(), 0, 0);
    }

    /** The weapon in {@code slotId}, or {@code ""} when the slot is clear. */
    public String weaponOf(String slotId) {
        String slot = slotId == null ? "" : slotId.trim();
        if (slot.isEmpty()) {
            return "";
        }
        for (Fitted fitted : weapons) {
            if (fitted.slotId().equals(slot)) {
                return fitted.weaponId();
            }
        }
        return "";
    }

    public boolean hasWeapon(String slotId) {
        return !weaponOf(slotId).isEmpty();
    }

    /** The same fit with one slot set (or cleared, for an empty weapon id). */
    public CoopSandboxFit withWeapon(String slotId, String weaponId) {
        String slot = slotId == null ? "" : slotId.trim();
        if (slot.isEmpty()) {
            return this;
        }
        Map<String, String> bySlot = new LinkedHashMap<>();
        for (Fitted fitted : weapons) {
            bySlot.put(fitted.slotId(), fitted.weaponId());
        }
        String weapon = weaponId == null ? "" : weaponId.trim();
        if (weapon.isEmpty()) {
            bySlot.remove(slot);
        } else {
            bySlot.put(slot, weapon);
        }
        List<Fitted> next = new ArrayList<>(bySlot.size());
        for (Map.Entry<String, String> entry : bySlot.entrySet()) {
            next.add(new Fitted(entry.getKey(), entry.getValue()));
        }
        return new CoopSandboxFit(next, hullMods, sMods, vents, caps);
    }

    /** The same fit with one hullmod on or off. */
    public CoopSandboxFit withHullMod(String modId, boolean on) {
        return new CoopSandboxFit(weapons, toggled(hullMods, modId, on), sMods, vents, caps);
    }

    /** The same fit with one S-mod on or off. */
    public CoopSandboxFit withSMod(String modId, boolean on) {
        return new CoopSandboxFit(weapons, hullMods, toggled(sMods, modId, on), vents, caps);
    }

    public CoopSandboxFit withVents(int value) {
        return new CoopSandboxFit(weapons, hullMods, sMods, value, caps);
    }

    public CoopSandboxFit withCaps(int value) {
        return new CoopSandboxFit(weapons, hullMods, sMods, vents, value);
    }

    public boolean hasHullMod(String modId) {
        return hullMods.contains(nullToEmpty(modId));
    }

    public boolean hasSMod(String modId) {
        return sMods.contains(nullToEmpty(modId));
    }

    /** True when nothing is fitted: no weapons, no mods, no extra flux. */
    public boolean isEmpty() {
        return weapons.isEmpty() && hullMods.isEmpty() && sMods.isEmpty() && vents == 0 && caps == 0;
    }

    public int weaponCount() {
        int count = 0;
        for (Fitted fitted : weapons) {
            if (fitted.isFitted()) {
                count++;
            }
        }
        return count;
    }

    /** A one-line description for the feed: {@code 5 weapons, 3 mods, 2 S-mods, 10 vents, 12 caps}. */
    public String summary() {
        StringBuilder sb = new StringBuilder(64);
        sb.append(weaponCount()).append(weaponCount() == 1 ? " weapon" : " weapons")
                .append(", ").append(hullMods.size())
                .append(hullMods.size() == 1 ? " mod" : " mods");
        if (!sMods.isEmpty()) {
            sb.append(", ").append(sMods.size())
                    .append(sMods.size() == 1 ? " S-mod" : " S-mods");
        }
        if (vents > 0 || caps > 0) {
            sb.append(", ").append(vents).append(" vents, ").append(caps).append(" caps");
        }
        return sb.toString();
    }

    // ---- wire -----------------------------------------------------------------------------------

    /** The fit as one delimited field: no newlines, no {@code |}, safe inside an op body. */
    public String encode() {
        StringBuilder sb = new StringBuilder(192);
        boolean any = false;
        if (!weapons.isEmpty()) {
            sb.append("W:");
            boolean firstSlot = true;
            for (Fitted fitted : weapons) {
                if (!fitted.isFitted()) {
                    continue;
                }
                if (!firstSlot) {
                    sb.append(';');
                }
                sb.append(fitted.slotId()).append('=').append(fitted.weaponId());
                firstSlot = false;
            }
            any = !firstSlot;
        }
        if (!hullMods.isEmpty()) {
            if (any) {
                sb.append('~');
            }
            sb.append("M:").append(String.join(",", hullMods));
            any = true;
        }
        if (!sMods.isEmpty()) {
            if (any) {
                sb.append('~');
            }
            sb.append("S:").append(String.join(",", sMods));
            any = true;
        }
        if (vents > 0) {
            if (any) {
                sb.append('~');
            }
            sb.append("V:").append(vents);
            any = true;
        }
        if (caps > 0) {
            if (any) {
                sb.append('~');
            }
            sb.append("C:").append(caps);
        }
        return sb.toString();
    }

    /** Parses {@link #encode()}; a blank or malformed body is an empty fit, never null. */
    public static CoopSandboxFit decode(String body) {
        if (body == null || body.isBlank()) {
            return empty();
        }
        List<Fitted> weapons = new ArrayList<>();
        List<String> mods = new ArrayList<>();
        List<String> sMods = new ArrayList<>();
        int vents = 0;
        int caps = 0;
        for (String section : body.split("~")) {
            if (section == null || section.isBlank()) {
                continue;
            }
            int colon = section.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String kind = section.substring(0, colon).trim();
            String value = section.substring(colon + 1).trim();
            switch (kind) {
                case "W" -> {
                    for (String pair : value.split(";")) {
                        int eq = pair.indexOf('=');
                        if (eq <= 0) {
                            continue;
                        }
                        String slot = pair.substring(0, eq).trim();
                        String weapon = pair.substring(eq + 1).trim();
                        if (!slot.isEmpty() && !weapon.isEmpty()) {
                            weapons.add(new Fitted(slot, weapon));
                        }
                    }
                }
                case "M" -> mods.addAll(splitIds(value));
                case "S" -> sMods.addAll(splitIds(value));
                case "V" -> vents = parseInt(value, 0);
                case "C" -> caps = parseInt(value, 0);
                default -> {
                    // A section from a future build is ignored rather than misread.
                }
            }
        }
        return new CoopSandboxFit(weapons, mods, sMods, vents, caps);
    }

    private static List<String> normaliseIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String id : ids) {
            String value = nullToEmpty(id).trim();
            if (!value.isEmpty()) {
                unique.add(value);
            }
        }
        return List.copyOf(unique);
    }

    private static List<String> toggled(List<String> ids, String modId, boolean on) {
        String value = nullToEmpty(modId).trim();
        if (value.isEmpty()) {
            return ids;
        }
        Set<String> next = new LinkedHashSet<>(ids);
        if (on) {
            next.add(value);
        } else {
            next.remove(value);
        }
        return List.copyOf(next);
    }

    private static List<String> splitIds(String value) {
        List<String> out = new ArrayList<>();
        if (value == null || value.isBlank()) {
            return out;
        }
        for (String id : value.split(",")) {
            String trimmed = id == null ? "" : id.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value == null ? "" : value.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
