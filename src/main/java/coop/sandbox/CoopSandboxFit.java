package coop.sandbox;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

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
 * <p>Wire form is one field, no newlines: {@code W:slot=weapon;...~M:mod,mod~S:smod~G:slot=1:L:1~V:12~C:34}.
 * Empty sections are omitted; a missing section is an empty value. {@code ~}, {@code :}, {@code ;},
 * {@code =} and {@code ,} are not legal characters in slot, weapon or hullmod ids, so the encoding
 * needs no escaping inside the fit itself.
 *
 * <p><b>Weapon groups are part of the fit.</b> A refit re-creates the hull, so a layout the engine
 * auto-generated would come back in its default shape; the player's 1-5 layout, linked/alternating
 * type and autofire default are therefore stored here and rebuilt explicitly by the catalog. A slot
 * with no assignment is group 1, linked, autofire on - the engine's own default - so an old wire
 * body without a {@code G} section keeps the behaviour it had.
 *
 * <p><b>Fighter wings are part of the fit too.</b> Each entry names a launch bay by slot id, not by
 * index, so a refit that re-creates the hull cannot shuffle the wing into another bay; the catalog
 * resolves the slot to the bay index the engine wants.
 */
public record CoopSandboxFit(List<Fitted> weapons, List<String> hullMods, List<String> sMods,
                             int vents, int caps, List<Group> groups, List<Wing> wings) {

    /** The highest weapon group the dialog offers, matching the cockpit's 1-5 keys. */
    public static final int MAX_GROUP = 5;
    /** The lowest weapon group; groups are 1-based because that is what the player presses. */
    public static final int MIN_GROUP = 1;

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

    /**
     * One slot's weapon-group assignment. The engine stores type and autofire per group, not per
     * slot; this record repeats them so the wire and the dialog can carry a complete answer for one
     * slot. Normalisation clamps the group into 1-5 and canonicalises the type, so a malformed body
     * cannot produce a group the cockpit has no key for.
     */
    public record Group(String slotId, int group, String type, boolean autofire) {

        /** Linked fire: one trigger pull fires every weapon in the group. */
        public static final String LINKED = "LINKED";
        /** Alternating fire: the group cycles through its weapons. */
        public static final String ALTERNATING = "ALTERNATING";

        public Group {
            slotId = slotId == null ? "" : slotId.trim();
            group = Math.max(MIN_GROUP, Math.min(MAX_GROUP, group));
            type = canonGroupType(type);
        }

        public boolean isAlternating() {
            return ALTERNATING.equals(type);
        }

        /** True for the engine default: group 1, linked, autofire on. */
        public boolean isDefault() {
            return group == MIN_GROUP && LINKED.equals(type) && autofire;
        }
    }

    /** A default assignment for a slot: group 1, linked, autofire on. */
    public static Group defaultGroup(String slotId) {
        return new Group(slotId, MIN_GROUP, Group.LINKED, true);
    }

    /** One launch bay's fighter wing. The slot id, not an index, is what survives a hull rebuild. */
    public record Wing(String slotId, String wingId) {

        public Wing {
            slotId = slotId == null ? "" : slotId.trim();
            wingId = wingId == null ? "" : wingId.trim();
        }

        public boolean isFitted() {
            return !slotId.isEmpty() && !wingId.isEmpty();
        }
    }

    /** Canonical type: unknown or blank input is {@code LINKED}, never null. */
    static String canonGroupType(String value) {
        String text = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        if (text.startsWith("A")) {
            return Group.ALTERNATING;
        }
        return Group.LINKED;
    }

    /** The 1-5 group number a player presses, clamped so a bad wire value cannot break the HUD. */
    public static int clampGroup(int value) {
        return Math.max(MIN_GROUP, Math.min(MAX_GROUP, value));
    }

    /** Kept for the pre-groups call sites: a fit with no explicit layout. */
    public CoopSandboxFit(List<Fitted> weapons, List<String> hullMods, List<String> sMods,
                          int vents, int caps) {
        this(weapons, hullMods, sMods, vents, caps, List.of(), List.of());
    }

    /** Kept for the pre-wings call sites: a fit with groups but no fighters. */
    public CoopSandboxFit(List<Fitted> weapons, List<String> hullMods, List<String> sMods,
                          int vents, int caps, List<Group> groups) {
        this(weapons, hullMods, sMods, vents, caps, groups, List.of());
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
        Map<String, Group> groupBySlot = new LinkedHashMap<>();
        if (groups != null) {
            for (Group group : groups) {
                if (group != null && !group.slotId().isEmpty()) {
                    groupBySlot.put(group.slotId(), group);
                }
            }
        }
        groups = List.copyOf(groupBySlot.values());
        Map<String, Wing> wingBySlot = new LinkedHashMap<>();
        if (wings != null) {
            for (Wing wing : wings) {
                if (wing != null && !wing.slotId().isEmpty()) {
                    wingBySlot.put(wing.slotId(), wing);
                }
            }
        }
        wings = List.copyOf(wingBySlot.values());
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
        return new CoopSandboxFit(next, hullMods, sMods, vents, caps, groups, wings);
    }

    /** The same fit with one hullmod on or off. */
    public CoopSandboxFit withHullMod(String modId, boolean on) {
        return new CoopSandboxFit(weapons, toggled(hullMods, modId, on), sMods, vents, caps, groups,
                wings);
    }

    /** The same fit with one S-mod on or off. */
    public CoopSandboxFit withSMod(String modId, boolean on) {
        return new CoopSandboxFit(weapons, hullMods, toggled(sMods, modId, on), vents, caps, groups,
                wings);
    }

    public CoopSandboxFit withVents(int value) {
        return new CoopSandboxFit(weapons, hullMods, sMods, value, caps, groups, wings);
    }

    public CoopSandboxFit withCaps(int value) {
        return new CoopSandboxFit(weapons, hullMods, sMods, vents, value, groups, wings);
    }

    // ---- weapon groups --------------------------------------------------------------------------

    /** The assignment of one slot, or the group-1 default when the slot was never assigned. */
    public Group groupOf(String slotId) {
        String slot = slotId == null ? "" : slotId.trim();
        if (slot.isEmpty()) {
            return defaultGroup("");
        }
        for (Group group : groups) {
            if (group.slotId().equals(slot)) {
                return group;
            }
        }
        return new Group(slot, MIN_GROUP, groupType(MIN_GROUP), groupAutofire(MIN_GROUP));
    }

    /** The group number of one slot, 1-5. */
    public int groupNumberOf(String slotId) {
        return groupOf(slotId).group();
    }

    /** The type every slot of {@code group} shares; blank groups are linked. */
    public String groupType(int group) {
        for (Group value : groups) {
            if (value.group() == group) {
                return value.type();
            }
        }
        return Group.LINKED;
    }

    /** The autofire default of {@code group}; a blank group is autofire-on. */
    public boolean groupAutofire(int group) {
        for (Group value : groups) {
            if (value.group() == group) {
                return value.autofire();
            }
        }
        return true;
    }

    /** The group numbers that have an explicit assignment, ascending. */
    public List<Integer> groupNumbers() {
        Set<Integer> numbers = new TreeSet<>();
        for (Group group : groups) {
            numbers.add(group.group());
        }
        return List.copyOf(numbers);
    }

    /**
     * Moves one slot to {@code group}. The target group's type and autofire are adopted, because the
     * engine stores those per group: moving a linked slot into an alternating group must make it
     * alternate, or the dialog and the battle would disagree.
     */
    public CoopSandboxFit withGroup(String slotId, int group) {
        String slot = slotId == null ? "" : slotId.trim();
        if (slot.isEmpty()) {
            return this;
        }
        int target = clampGroup(group);
        return withGroup(new Group(slot, target, groupType(target), groupAutofire(target)));
    }

    /** The same fit with one slot's full assignment replaced. */
    public CoopSandboxFit withGroup(Group value) {
        if (value == null || value.slotId().isEmpty()) {
            return this;
        }
        Map<String, Group> bySlot = new LinkedHashMap<>();
        for (Group existing : groups) {
            bySlot.put(existing.slotId(), existing);
        }
        for (Map.Entry<String, Group> entry : new ArrayList<>(bySlot.entrySet())) {
            Group existing = entry.getValue();
            if (existing.group() == value.group() && !existing.slotId().equals(value.slotId())) {
                // The engine's group has one type and one autofire flag; keep every slot that is
                // already in this group consistent with the new answer.
                bySlot.put(entry.getKey(),
                        new Group(existing.slotId(), existing.group(), value.type(), value.autofire()));
            }
        }
        bySlot.put(value.slotId(), value);
        return new CoopSandboxFit(weapons, hullMods, sMods, vents, caps,
                new ArrayList<>(bySlot.values()), wings);
    }

    /** The same fit with one slot's group, type and autofire set in one edit. */
    public CoopSandboxFit withGroup(String slotId, int group, String type, boolean autofire) {
        return withGroup(new Group(slotId, group, type, autofire));
    }

    /** Drops the explicit layout: every slot falls back to group 1, linked, autofire on. */
    public CoopSandboxFit clearGroups() {
        return groups.isEmpty() ? this
                : new CoopSandboxFit(weapons, hullMods, sMods, vents, caps, List.of(), wings);
    }

    // ---- fighter wings --------------------------------------------------------------------------

    /** The wing id in one launch bay, or {@code ""} when the bay is empty. */
    public String wingOf(String slotId) {
        String slot = slotId == null ? "" : slotId.trim();
        if (slot.isEmpty()) {
            return "";
        }
        for (Wing wing : wings) {
            if (wing.slotId().equals(slot)) {
                return wing.wingId();
            }
        }
        return "";
    }

    public boolean hasWing(String slotId) {
        return !wingOf(slotId).isEmpty();
    }

    /** The same fit with one bay's wing set, or cleared for an empty wing id. */
    public CoopSandboxFit withWing(String slotId, String wingId) {
        String slot = slotId == null ? "" : slotId.trim();
        if (slot.isEmpty()) {
            return this;
        }
        Map<String, Wing> bySlot = new LinkedHashMap<>();
        for (Wing wing : wings) {
            bySlot.put(wing.slotId(), wing);
        }
        String value = wingId == null ? "" : wingId.trim();
        if (value.isEmpty()) {
            bySlot.remove(slot);
        } else {
            bySlot.put(slot, new Wing(slot, value));
        }
        return new CoopSandboxFit(weapons, hullMods, sMods, vents, caps, groups,
                new ArrayList<>(bySlot.values()));
    }

    /** How many bays carry a wing. */
    public int wingCount() {
        int count = 0;
        for (Wing wing : wings) {
            if (wing.isFitted()) {
                count++;
            }
        }
        return count;
    }

    public boolean hasHullMod(String modId) {
        return hullMods.contains(nullToEmpty(modId));
    }

    public boolean hasSMod(String modId) {
        return sMods.contains(nullToEmpty(modId));
    }

    /** True when nothing is fitted: no weapons, no mods, no extra flux, no wings. */
    public boolean isEmpty() {
        return weapons.isEmpty() && hullMods.isEmpty() && sMods.isEmpty() && vents == 0 && caps == 0
                && wings.isEmpty();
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
        if (!wings.isEmpty()) {
            sb.append(", ").append(wings.size())
                    .append(wings.size() == 1 ? " wing" : " wings");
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
        if (!groups.isEmpty()) {
            if (any) {
                sb.append('~');
            }
            sb.append("G:");
            boolean firstGroup = true;
            for (Group group : groups) {
                if (!firstGroup) {
                    sb.append(';');
                }
                sb.append(group.slotId()).append('=').append(group.group()).append(':')
                        .append(group.isAlternating() ? 'A' : 'L').append(':')
                        .append(group.autofire() ? '1' : '0');
                firstGroup = false;
            }
            any = true;
        }
        if (!wings.isEmpty()) {
            if (any) {
                sb.append('~');
            }
            sb.append("F:");
            boolean firstWing = true;
            for (Wing wing : wings) {
                if (!firstWing) {
                    sb.append(';');
                }
                sb.append(wing.slotId()).append('=').append(wing.wingId());
                firstWing = false;
            }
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
        List<Group> groups = new ArrayList<>();
        List<Wing> wings = new ArrayList<>();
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
                case "G" -> {
                    for (String entry : value.split(";")) {
                        int eq = entry.indexOf('=');
                        if (eq <= 0) {
                            continue;
                        }
                        String slot = entry.substring(0, eq).trim();
                        String rest = entry.substring(eq + 1).trim();
                        String[] parts = rest.split(":");
                        int number = parseInt(parts.length > 0 ? parts[0] : "", 1);
                        String type = parts.length > 1 ? parts[1] : "L";
                        boolean autofire = parts.length <= 2 || !"0".equals(parts[2].trim());
                        if (!slot.isEmpty()) {
                            groups.add(new Group(slot, number, type, autofire));
                        }
                    }
                }
                case "V" -> vents = parseInt(value, 0);
                case "C" -> caps = parseInt(value, 0);
                case "F" -> {
                    for (String pair : value.split(";")) {
                        int eq = pair.indexOf('=');
                        if (eq <= 0) {
                            continue;
                        }
                        String slot = pair.substring(0, eq).trim();
                        String wing = pair.substring(eq + 1).trim();
                        if (!slot.isEmpty() && !wing.isEmpty()) {
                            wings.add(new Wing(slot, wing));
                        }
                    }
                }
                default -> {
                    // A section from a future build is ignored rather than misread.
                }
            }
        }
        return new CoopSandboxFit(weapons, mods, sMods, vents, caps, groups, wings);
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
