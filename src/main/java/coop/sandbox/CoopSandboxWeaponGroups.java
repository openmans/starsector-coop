package coop.sandbox;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * R11.2: the weapon-group layout a fit asks the engine to build, as data.
 *
 * <p>The cockpit shows groups by <em>index</em>: key 1 is the first group, key 5 the fifth, and
 * {@code selectedGroup} in battle is that index. A layout with a hole therefore cannot be compacted:
 * if the player put a gun in group 2 and nothing in group 1, the engine still needs a group 1 so that
 * key 2 stays key 2. This class builds exactly that dense list - one {@code Plan} per number from 1
 * to the highest used, empty groups included - and the catalog turns each plan into one
 * {@code WeaponGroupSpec}.
 *
 * <p>The rules are the engine's own, spelled out: a slot with no assignment is group 1, linked,
 * autofire on; the type and autofire flag belong to the group, so the first assignment that names a
 * group decides both for every slot in it. Everything here is pure so the dialog, the builder and the
 * tests read the same table.
 */
public final class CoopSandboxWeaponGroups {

    /** One group the engine will be asked to create, with the slots that fire in it. */
    public record Plan(int group, boolean alternating, boolean autofire, List<String> slots) {

        public Plan {
            group = CoopSandboxFit.clampGroup(group);
            slots = slots == null ? List.of() : List.copyOf(slots);
        }

        public boolean isEmpty() {
            return slots.isEmpty();
        }

        /** {@code Group 2: alternating, autofire on (3 slots)} for the panel and the tests. */
        public String describe() {
            return "Group " + group + ": " + (alternating ? "alternating" : "linked")
                    + ", autofire " + (autofire ? "on" : "off") + " (" + slots.size() + " slots)";
        }
    }

    private CoopSandboxWeaponGroups() {
    }

    /**
     * The dense plan for one variant. {@code fittedSlotIds} is every slot that holds a weapon after
     * the fit was applied (built-ins included: the engine groups them too), in the variant's own
     * order; {@code assignments} is the fit's layout.
     *
     * @return one plan per group number 1..highest used; empty when nothing is fitted
     */
    public static List<Plan> build(List<String> fittedSlotIds, List<CoopSandboxFit.Group> assignments) {
        if (fittedSlotIds == null || fittedSlotIds.isEmpty()) {
            return List.of();
        }
        Map<String, CoopSandboxFit.Group> bySlot = new LinkedHashMap<>();
        if (assignments != null) {
            for (CoopSandboxFit.Group group : assignments) {
                if (group != null && !group.slotId().isEmpty()) {
                    bySlot.put(group.slotId(), group);
                }
            }
        }
        TreeMap<Integer, List<String>> byGroup = new TreeMap<>();
        int highest = 0;
        for (String slotId : fittedSlotIds) {
            if (slotId == null || slotId.isBlank()) {
                continue;
            }
            CoopSandboxFit.Group assignment = bySlot.get(slotId);
            int group = assignment == null ? CoopSandboxFit.MIN_GROUP : assignment.group();
            byGroup.computeIfAbsent(group, key -> new ArrayList<>()).add(slotId);
            highest = Math.max(highest, group);
        }
        if (highest == 0) {
            return List.of();
        }
        List<Plan> out = new ArrayList<>(highest);
        for (int group = CoopSandboxFit.MIN_GROUP; group <= highest; group++) {
            CoopSandboxFit.Group sample = firstAssignment(bySlot, group);
            String type = sample == null ? CoopSandboxFit.Group.LINKED : sample.type();
            boolean autofire = sample == null || sample.autofire();
            List<String> slots = byGroup.get(group);
            out.add(new Plan(group, CoopSandboxFit.Group.ALTERNATING.equals(type), autofire,
                    slots == null ? List.of() : slots));
        }
        return List.copyOf(out);
    }

    private static CoopSandboxFit.Group firstAssignment(Map<String, CoopSandboxFit.Group> bySlot,
                                                        int group) {
        for (CoopSandboxFit.Group value : bySlot.values()) {
            if (value.group() == group) {
                return value;
            }
        }
        return null;
    }

    /** The group a slot ends up in, considering the default. */
    public static int groupOf(String slotId, List<CoopSandboxFit.Group> assignments) {
        if (assignments != null) {
            for (CoopSandboxFit.Group group : assignments) {
                if (group != null && group.slotId().equals(slotId)) {
                    return group.group();
                }
            }
        }
        return CoopSandboxFit.MIN_GROUP;
    }

    /** The next type in the dialog's two-state cycle. */
    public static String nextType(String type) {
        return CoopSandboxFit.Group.ALTERNATING.equals(CoopSandboxFit.canonGroupType(type))
                ? CoopSandboxFit.Group.LINKED : CoopSandboxFit.Group.ALTERNATING;
    }

    /** The next group number in the cockpit's 1-5 cycle. */
    public static int nextGroup(int group) {
        int clamped = CoopSandboxFit.clampGroup(group);
        return clamped >= CoopSandboxFit.MAX_GROUP ? CoopSandboxFit.MIN_GROUP : clamped + 1;
    }
}
