package coop.campaign;

import java.util.function.Predicate;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.ModManagerAPI;
import com.fs.starfarer.api.SettingsAPI;

import coop.util.CoopLog;

/**
 * Mod-presence checks for the contact journal, without ever reaching into a mod's own classes.
 *
 * <p><b>Why nothing more than a presence check.</b> Nexerelin replaces and extends the contact
 * layer with agents, saboteurs, diplomacy and invasions, all implemented in its own classes and its
 * own intel types. Reading those would need reflection into another mod's internals — brittle across
 * its versions and explicitly out of bounds here. So the mod asks the engine's public mod manager one
 * question, {@code isModEnabled("nexerelin")}, and the answer only decides what the log and the docs
 * say. The contact journal itself is namespaced to vanilla {@code BaseHubMission} contact jobs, so
 * it neither needs nor touches Nexerelin's state; the honest limit (agents and invasions are not
 * synchronised) is recorded in {@code docs/ROADMAP_V2.md} and the player limitations page.
 */
public final class CoopContactCompat {

    /** The mod id Nexerelin registers in {@code mod_info.json}. */
    public static final String NEXERELIN_MOD_ID = "nexerelin";

    private CoopContactCompat() {
    }

    /** Engine-side check; false on any failure (no settings yet, no mod manager). */
    public static boolean nexerelinEnabled() {
        return isEnabled(NEXERELIN_MOD_ID, CoopContactCompat::engineModEnabled);
    }

    /**
     * The pure decision, so the table is unit-tested without a game: a null/blank id is never
     * enabled, and a lookup that throws is treated as "not enabled" rather than crashing a session
     * start.
     */
    static boolean isEnabled(String modId, Predicate<String> lookup) {
        if (modId == null || modId.trim().isEmpty() || lookup == null) {
            return false;
        }
        try {
            return lookup.test(modId.trim());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopContactCompat.class,
                    "Mod-presence check for " + modId + " failed; assuming it is not enabled", ex);
            return false;
        }
    }

    private static boolean engineModEnabled(String modId) {
        SettingsAPI settings = Global.getSettings();
        if (settings == null) {
            return false;
        }
        ModManagerAPI manager = settings.getModManager();
        return manager != null && manager.isModEnabled(modId);
    }
}
