package coop.sandbox;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * R11.2: the eight one-click presets and the wave templates, as pure data.
 *
 * <p>A preset exists for one reason: a feature of the mod can only be judged by looking at it in a
 * live battle, and assembling the right hulls by hand - the right sizes, on the right sides, at the
 * right distance, facing each other - is five minutes of clicking per test. Each blueprint here is
 * the answer to "what must be on the field for this feature to be visible immediately": which hulls,
 * which side, where relative to the anchor, which shield, whether it starts phased.
 *
 * <p><b>No engine ids beyond the hull.</b> A part names a vanilla hull id and, optionally, a
 * variant hint; the authority resolves the stock variant through the same catalog the picker uses,
 * so a hull whose variants are named differently in a modded install still spawns - fitted, or bare
 * if nothing resolves. That is why a preset cannot rot when a game build renames a variant file.
 *
 * <p><b>Placement is relative.</b> Offsets are in world units from the anchor the caller supplies
 * (the cursor, the pilot, or the line of battle), enemies to the +y side, allies around the anchor:
 * the same blueprint therefore works wherever the player asked for it.
 *
 * <p><b>Waves are blueprints too.</b> "Spawn a wave of three enemy frigates" is the same shape with
 * an enemy-only team mix, so the authority has one spawn path for presets, waves and the arena reset.
 */
public final class CoopSandboxPresets {

    /** One ship a blueprint asks for, relative to the blueprint's anchor. */
    public record Part(String hullId, String variantHint, String name, int team,
                       float dx, float dy, float facing, boolean aiEnabled, boolean frozen,
                       ShieldShape shield, float shieldArc, boolean phased) {

        public Part {
            hullId = hullId == null ? "" : hullId.trim();
            variantHint = variantHint == null ? "" : variantHint.trim();
            name = name == null ? "" : name.trim();
            team = CoopSandboxControls.normaliseTeam(team);
            dx = Float.isFinite(dx) ? dx : 0f;
            dy = Float.isFinite(dy) ? dy : 0f;
            facing = Float.isFinite(facing) ? facing : 0f;
            shield = shield == null ? ShieldShape.AS_FITTED : shield;
            shieldArc = Math.max(0f, Math.min(360f, shieldArc));
        }

        /** A plain ally or enemy with no shield override, the common case. */
        static Part of(String hullId, int team, float dx, float dy, float facing) {
            return new Part(hullId, "", "", team, dx, dy, facing, true, false,
                    ShieldShape.AS_FITTED, 0f, false);
        }

        static Part shielded(String hullId, int team, float dx, float dy, float facing,
                             ShieldShape shield, float arc) {
            return new Part(hullId, "", "", team, dx, dy, facing, true, false, shield, arc, false);
        }

        /** What the report and the log call it: {@code enforcer (ally, 0,-220)}. */
        public String describe() {
            return (name.isEmpty() ? hullId : name) + " ("
                    + CoopSandboxControls.teamLabel(team) + ", " + Math.round(dx) + ","
                    + Math.round(dy) + ")" + (phased ? " phased" : "");
        }
    }

    /** The shield a preset forces on a hull, or {@link #AS_FITTED} to leave it alone. */
    public enum ShieldShape {
        /** Keep whatever the hull shipped with. */
        AS_FITTED,
        /** No shield. */
        NONE,
        /** A front shield with a narrow arc: the "sector" test. */
        FRONT_SECTOR,
        /** An omni shield with a full 360 arc: the "full turn" test. */
        OMNI_FULL
    }

    /** One named set of hulls. Presets and waves share the shape. */
    public record Blueprint(String id, String label, String hint, List<Part> parts) {

        public Blueprint {
            id = id == null ? "" : id.trim();
            label = label == null ? "" : label.trim();
            hint = hint == null ? "" : hint.trim();
            parts = parts == null ? List.of() : List.copyOf(parts);
        }

        public int size() {
            return parts.size();
        }

        public int enemyCount() {
            int count = 0;
            for (Part part : parts) {
                if (part.team() == CoopSandboxShip.TEAM_ENEMY) {
                    count++;
                }
            }
            return count;
        }

        public int allyCount() {
            int count = 0;
            for (Part part : parts) {
                if (part.team() == CoopSandboxShip.TEAM_PLAYER) {
                    count++;
                }
            }
            return count;
        }

        /** {@code Shield: 3 ships (2 ally, 1 enemy)}. */
        public String summary() {
            return label + ": " + size() + (size() == 1 ? " ship" : " ships") + " ("
                    + allyCount() + " ally, " + enemyCount() + " enemy)";
        }
    }

    /** The eight presets, in the order the panel lists them. */
    private static final List<Blueprint> PRESETS = buildPresets();

    /** The wave templates, in the order the panel cycles them. */
    private static final List<Blueprint> WAVES = buildWaves();

    private CoopSandboxPresets() {
    }

    public static List<Blueprint> presets() {
        return PRESETS;
    }

    public static List<Blueprint> waves() {
        return WAVES;
    }

    /** A preset by id, or null. Case-insensitive, trimmed. */
    public static Blueprint presetById(String id) {
        return byId(PRESETS, id);
    }

    /** A wave template by id, or null. */
    public static Blueprint waveById(String id) {
        return byId(WAVES, id);
    }

    /** The ids of the presets, for tests and the report. */
    public static List<String> presetIds() {
        List<String> ids = new ArrayList<>();
        for (Blueprint blueprint : PRESETS) {
            ids.add(blueprint.id());
        }
        return ids;
    }

    /** The next wave template id after {@code current}, wrapping; the first one for unknown ids. */
    public static String nextWaveId(String current) {
        if (WAVES.isEmpty()) {
            return "";
        }
        String value = current == null ? "" : current.trim();
        for (int i = 0; i < WAVES.size(); i++) {
            if (WAVES.get(i).id().equals(value)) {
                return WAVES.get((i + 1) % WAVES.size()).id();
            }
        }
        return WAVES.get(0).id();
    }

    private static Blueprint byId(List<Blueprint> blueprints, String id) {
        String value = id == null ? "" : id.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return null;
        }
        for (Blueprint blueprint : blueprints) {
            if (blueprint.id().equals(value)) {
                return blueprint;
            }
        }
        return null;
    }

    // ---- the eight presets -----------------------------------------------------------------------

    private static List<Blueprint> buildPresets() {
        List<Blueprint> out = new ArrayList<>();

        // 1. Shield: a front sector and a full omni shield side by side, with a shooter opposite.
        out.add(new Blueprint("shield", "Shield",
                "sector vs full-turn shield, with something to shoot at them",
                List.of(Part.shielded("enforcer", CoopSandboxShip.TEAM_PLAYER, -260f, 0f, 90f,
                                ShieldShape.FRONT_SECTOR, 120f),
                        Part.shielded("falcon", CoopSandboxShip.TEAM_PLAYER, 260f, 0f, 90f,
                                ShieldShape.OMNI_FULL, 360f),
                        Part.of("lasher", CoopSandboxShip.TEAM_ENEMY, 0f, 900f, 270f))));

        // 2. Missiles: a slow, tough target and two missile boats at range.
        out.add(new Blueprint("missiles", "Missiles",
                "slow target plus two missile boats: watch the projectiles and the hits",
                List.of(Part.of("dominator", CoopSandboxShip.TEAM_PLAYER, 0f, 0f, 90f),
                        Part.of("manticore", CoopSandboxShip.TEAM_ENEMY, -320f, 950f, 270f),
                        Part.of("manticore", CoopSandboxShip.TEAM_ENEMY, 320f, 950f, 270f))));

        // 3. Beams: a beam platform against a shielded brick.
        out.add(new Blueprint("beams", "Beams",
                "beam platform opposite a shielded hull: watch the beam and the shield arc",
                List.of(Part.shielded("enforcer", CoopSandboxShip.TEAM_PLAYER, 0f, 0f, 90f,
                                ShieldShape.OMNI_FULL, 360f),
                        Part.of("sunder", CoopSandboxShip.TEAM_ENEMY, 0f, 900f, 270f))));

        // 4. Fighters: two carriers so wings, launch bays and the fighter stream are on screen.
        out.add(new Blueprint("fighters", "Fighters",
                "two carriers: wings, launch bays and the per-fighter stream",
                List.of(Part.of("condor", CoopSandboxShip.TEAM_PLAYER, -280f, 0f, 90f),
                        Part.of("mora", CoopSandboxShip.TEAM_ENEMY, 280f, 900f, 270f))));

        // 5. Station: a station parent with its mounted modules.
        out.add(new Blueprint("station", "Station modules",
                "a station parent with its modules, and a frigate to shoot at it",
                List.of(Part.of("station1", CoopSandboxShip.TEAM_PLAYER, 0f, 0f, 90f),
                        Part.of("lasher", CoopSandboxShip.TEAM_ENEMY, 0f, 1100f, 270f))));

        // 6. Ship swap: two own hulls next to each other, so X has somewhere to go.
        out.add(new Blueprint("swap", "Ship swap",
                "two own hulls side by side: take one, press X to switch",
                List.of(Part.of("wolf", CoopSandboxShip.TEAM_PLAYER, -200f, 0f, 90f),
                        Part.of("hammerhead", CoopSandboxShip.TEAM_PLAYER, 200f, 0f, 90f))));

        // 7. Weapon groups: a hull with five distinct mounts, plus a target.
        out.add(new Blueprint("groups", "Weapon groups",
                "a hull with five weapon mounts: the group layout is visible and editable",
                List.of(Part.of("eagle", CoopSandboxShip.TEAM_PLAYER, 0f, 0f, 90f),
                        Part.of("lasher", CoopSandboxShip.TEAM_ENEMY, 0f, 900f, 270f))));

        // 8. Phase/cloak: a phase hull that starts phased, so the cloak is on screen immediately.
        out.add(new Blueprint("phase", "Phase / cloak",
                "a phase hull that starts phased, next to a normal target",
                List.of(new Part("shade", "", "Shade (phased)", CoopSandboxShip.TEAM_PLAYER,
                                -160f, 0f, 90f, true, false, ShieldShape.AS_FITTED, 0f, true),
                        Part.of("lasher", CoopSandboxShip.TEAM_ENEMY, 0f, 900f, 270f))));

        return List.copyOf(out);
    }

    // ---- the wave templates ---------------------------------------------------------------------

    private static List<Blueprint> buildWaves() {
        List<Blueprint> out = new ArrayList<>();

        out.add(new Blueprint("frigates3", "3 enemy frigates",
                "three frigates on the enemy side, fanned out",
                List.of(Part.of("lasher", CoopSandboxShip.TEAM_ENEMY, -320f, 0f, 270f),
                        Part.of("wolf", CoopSandboxShip.TEAM_ENEMY, 0f, 0f, 270f),
                        Part.of("hound", CoopSandboxShip.TEAM_ENEMY, 320f, 0f, 270f))));

        out.add(new Blueprint("destroyers2", "2 enemy destroyers",
                "a gun destroyer and a beam destroyer",
                List.of(Part.of("enforcer", CoopSandboxShip.TEAM_ENEMY, -280f, 0f, 270f),
                        Part.of("sunder", CoopSandboxShip.TEAM_ENEMY, 280f, 0f, 270f))));

        out.add(new Blueprint("mixed", "Cruiser and two frigates",
                "one enemy cruiser with a frigate screen",
                List.of(Part.of("falcon", CoopSandboxShip.TEAM_ENEMY, 0f, 120f, 270f),
                        Part.of("lasher", CoopSandboxShip.TEAM_ENEMY, -330f, 0f, 270f),
                        Part.of("lasher", CoopSandboxShip.TEAM_ENEMY, 330f, 0f, 270f))));

        return List.copyOf(out);
    }
}
