package coop.ui;

import coop.ambient.CoopTitleScreenBridge;

/**
 * Shared in-game RU / EN language state for all Starsector Coop UI surfaces (Title Screen CO-OP
 * panel, {@code F7} campaign dialog, {@code Intel -> Coop Options}, {@code Intel -> Coop Session},
 * Lobby, Partner Comm Link, Ally Battle Reinforcement, Trade, and Chat).
 *
 * <p>In a live game the language comes from the same preference the desktop launcher uses
 * ({@link #initFromPreferences()}), and — like the launcher — an English value saved before the
 * Russian-by-default build is dropped once, so a player who never touched the switch opens the mod
 * in Russian. Unit tests start with no explicit choice: {@link #isRussian()} stays English for the
 * internal surfaces (deterministic tests), while {@link #isRussianPlayerUi()} — what the title card
 * and the Host / Join window read — already answers Russian, as the shipped default does.
 */
public final class CoopUiLang {

    /** Stamped once, the first time a Russian-by-default build resolves the preference. */
    static final String RU_DEFAULT_MARKER = "1";

    private static volatile Boolean russianOverride;

    private CoopUiLang() {
    }

    /** Loads the persisted RU / EN preference (with the one-shot RU-default migration) at startup. */
    public static void initFromPreferences() {
        if (russianOverride == null) {
            russianOverride = CoopTitleScreenBridge.loadPreferRussianWithMigration();
        }
    }

    /** Returns {@code true} when the player explicitly chose Russian; {@code false} otherwise. */
    public static boolean isRussian() {
        Boolean v = russianOverride;
        return v != null && v;
    }

    /**
     * The language the player-facing windows (title screen card, Host / Join dialog) open in:
     * Russian unless English was chosen explicitly. This is the "RU by default" rule; the internal
     * feed and log surfaces keep {@link #isRussian()} so their tests stay deterministic.
     */
    public static boolean isRussianPlayerUi() {
        Boolean v = russianOverride;
        return v == null || v;
    }

    /** Sets the live UI language without persisting (useful for tests). */
    public static void setRussian(boolean russian) {
        russianOverride = russian;
    }

    /** Sets the live UI language and remembers it for both the in-game UI and the launcher. */
    public static void setRussianPersisted(boolean russian) {
        russianOverride = russian;
        try {
            if (com.fs.starfarer.api.Global.getSettings() != null) {
                CoopTitleScreenBridge.savePreferRussian(russian);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Resets override back to the default test state (no explicit choice). */
    public static void resetForTests() {
        russianOverride = null;
    }

    /** Toggles RU <-> EN live and persists the choice for both in-game UI and desktop launcher. */
    public static boolean toggle() {
        boolean next = !isRussianPlayerUi();
        setRussianPersisted(next);
        return next;
    }

    /** Returns {@code ru} when Russian is active, otherwise {@code en}. */
    public static String tr(String en, String ru) {
        return isRussian() ? ru : en;
    }

    /** Same as {@link #tr(String, String)} but honours the RU-by-default rule for player windows. */
    public static String trPlayerUi(String en, String ru) {
        return isRussianPlayerUi() ? ru : en;
    }

    /**
     * The one-shot migration decision, separated so a test can state it without a preference store:
     * a saved English value from before the Russian-by-default marker is the old default following
     * the player across releases, not a choice, so it is dropped once.
     */
    static boolean shouldDropStaleEnglish(String marker, String saved) {
        return !RU_DEFAULT_MARKER.equals(marker) && "EN".equalsIgnoreCase(saved == null ? "" : saved);
    }

    /** A stored value to a language: only an explicit {@code EN} is English, everything else is RU. */
    static boolean resolveSavedRussian(String saved) {
        return !"EN".equalsIgnoreCase(saved == null ? "" : saved);
    }

    /** Segment labels for the Host / Join header: {@code {"RU", "EN"}}. */
    public static String[] languageSegments() {
        return new String[] { "RU", "EN" };
    }

    /** Full button label for Intel pages and menus. */
    public static String toggleButtonLabel() {
        return isRussian() ? "Язык: RU / EN (переключить на EN)" : "Language: EN / RU (switch to RU)";
    }

    /** Compact button label for tight headers. */
    public static String shortToggleLabel() {
        return isRussian() ? "RU / EN" : "EN / RU";
    }
}
