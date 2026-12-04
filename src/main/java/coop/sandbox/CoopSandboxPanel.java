package coop.sandbox;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;

/**
 * R11: the sandbox's in-combat panel, as a pure state machine.
 *
 * <p>Vanilla has no dialog inside a battle, so the sandbox's picker/fit/roster UI is drawn over the
 * arena by {@code CoopSandboxOverlay}. This class is everything about that panel that is not OpenGL:
 * which tab is open, which row is selected, what Enter does, which rectangle a click landed on, and
 * which engine action the caller must run. Splitting it out is what makes the UI testable without a
 * game - the tests drive keys and clicks into this object and assert the actions, exactly as the
 * combat plugin will.
 *
 * <p><b>One flat row list.</b> Every tab is a vertical list of rows: filters, hulls, variants, ships,
 * slots, weapons, hullmods, buttons. Up/Down moves the selection, Enter activates the row, the mouse
 * activates the row under the pointer. A single navigation model means keyboard and mouse can never
 * disagree about what a row is, and a header is a row that navigation skips.
 *
 * <p><b>Selection follows the arena identity.</b> The panel selects a {@code CoopSandboxShip.id}, not
 * a net id, because a refit changes the net id while the player is looking at the same ship.
 *
 * <p><b>Nothing here touches the engine.</b> {@link #layout} produces rectangles in UI coordinates
 * (origin bottom-left, the space the HUD draws in); the caller renders them and feeds clicks back in.
 */
public final class CoopSandboxPanel {

    /** The tabs a sandbox player works through: make a hull, use a hull, fit it, drive the scene. */
    public enum Tab {
        SPAWN,
        SHIPS,
        FIT,
        /** R11.2: the scene (pause, time, spawn point, waves, presets) and the session counters. */
        SCENE
    }

    /** Inside the fit tab: the fit itself, the weapons for one slot, or the wing for one bay. */
    public enum Screen {
        LIST,
        WEAPONS,
        WINGS
    }

    /** What a row or a key asks for. Selection acts stay inside the panel; the rest reach the caller. */
    public enum Act {
        NONE,
        SELECT_HULL,
        SELECT_VARIANT,
        SELECT_SHIP,
        SELECT_SLOT,
        PICK_WEAPON,
        CLEAR_SLOT,
        /** Open the wing picker for one launch bay. */
        SELECT_BAY,
        PICK_WING,
        CLEAR_WING,
        /** Cycle the picked slot's weapon group 1-5. */
        CYCLE_SLOT_GROUP,
        /** Flip the picked slot's group between linked and alternating. */
        CYCLE_GROUP_TYPE,
        /** Toggle the picked slot's group autofire default. */
        TOGGLE_GROUP_AUTOFIRE,
        TOGGLE_MOD,
        /** Make an installed hullmod a built-in (S-mod), or take that back. */
        TOGGLE_SMOD,
        VENTS_MINUS,
        VENTS_PLUS,
        CAPS_MINUS,
        CAPS_PLUS,
        BACK,
        CLOSE,
        CYCLE_SIZE,
        CYCLE_FACTION,
        SPAWN,
        SPAWN_FLAGSHIP,
        OPEN_FIT,
        SEAT,
        RELEASE_SEAT,
        TOGGLE_AI,
        TOGGLE_TEAM,
        REMOVE_SHIP,
        REMOVE_LAST,
        REMOVE_ALL,
        APPLY_FIT,
        /** Save the draft into the sandbox's own variant list. */
        SAVE_FIT,
        /** Copy another hull's fit into this draft; shipId is the source. */
        COPY_FIT,
        /** Reset the draft to the hull's first stock variant. */
        RESET_STOCK,
        /** Reset the draft to the saved fit this hull was spawned from. */
        RESET_SAVED,
        COPY_REPORT,
        END_SANDBOX,
        // ---- R11.2: hull controls on the selected hull ----
        /** Move the selected hull to the point the caller read from the cursor. */
        TELEPORT_TO_CURSOR,
        ROTATE_90,
        ROTATE_180,
        /** Spawn a copy of the selected hull next to it. */
        CLONE,
        /** Blow the selected hull up through the damage model. */
        KILL,
        HP_DOWN,
        HP_UP,
        HP_FULL,
        HP_HALF,
        FLUX_ZERO,
        FLUX_HALF,
        FLUX_FULL,
        CR_FULL,
        CR_HALF,
        CR_ZERO,
        TOGGLE_INVULN,
        TOGGLE_FREEZE,
        TEAM_ALLY,
        TEAM_ENEMY,
        TEAM_NEUTRAL,
        // ---- R11.2: the scene ----
        /** Cycle the arena's time multiplier (1x -> 0.5x -> 0.25x -> 1x). */
        TIME_CYCLE,
        TOGGLE_PAUSE,
        SPAWN_AT_CURSOR,
        SPAWN_AT_SHIP,
        SPAWN_ON_LINE,
        CLEAR_ALL,
        RESET_ARENA,
        /** Cycle the wave template the "spawn the wave" row uses. */
        WAVE_NEXT,
        /** Spawn the selected wave template around the anchor. */
        WAVE,
        /** Place one of the eight feature presets. */
        PRESET,
        TOGGLE_VERBOSE,
        // ---- R11.2: the observer's camera ----
        FOCUS_NEXT,
        FOCUS_PREV,
        FOCUS_OFF
    }

    /** One engine action, with the arena ship it concerns (0 for a global action). */
    public record Action(Act act, long shipId, int index, String text) {

        public static final Action NONE = new Action(Act.NONE, 0L, 0, "");

        public Action {
            act = act == null ? Act.NONE : act;
            text = text == null ? "" : text.trim();
        }

        public boolean isNone() {
            return act == Act.NONE;
        }

        public static Action of(Act act) {
            return new Action(act, 0L, 0, "");
        }
    }

    /** A rectangle in UI coordinates, origin bottom-left. */
    public record Rect(float x, float y, float w, float h) {

        public Rect {
            w = Math.max(0f, w);
            h = Math.max(0f, h);
        }

        public boolean contains(float px, float py) {
            return px >= x && px <= x + w && py >= y && py <= y + h;
        }
    }

    /** One weapon slot of the ship being fitted, with its current weapon and firing group. */
    public record SlotRow(String slotId, String label, String weaponId, String weaponName,
                          int group, String groupType, boolean autofire) {

        /** Kept for callers that only know the weapon; the slot is group 1, linked, autofire on. */
        public SlotRow(String slotId, String label, String weaponId, String weaponName) {
            this(slotId, label, weaponId, weaponName, CoopSandboxFit.MIN_GROUP,
                    CoopSandboxFit.Group.LINKED, true);
        }

        public SlotRow {
            slotId = slotId == null ? "" : slotId.trim();
            label = label == null ? "" : label.trim();
            weaponId = weaponId == null ? "" : weaponId.trim();
            weaponName = weaponName == null ? "" : weaponName.trim();
            group = CoopSandboxFit.clampGroup(group);
            groupType = CoopSandboxFit.canonGroupType(groupType);
        }

        public boolean isAlternating() {
            return CoopSandboxFit.Group.ALTERNATING.equals(groupType);
        }

        public String rowLabel() {
            String fitted = weaponId.isEmpty()
                    ? "(empty)" : (weaponName.isEmpty() ? weaponId : weaponName);
            String layout = "  [G" + group + (isAlternating() ? " ALT" : "")
                    + (autofire ? "" : " noAF") + "]";
            return label + "  ->  " + fitted + layout;
        }
    }

    /** One compatible weapon in the weapon-picking screen. */
    public record WeaponRow(String weaponId, String label, boolean fitted) {

        public WeaponRow {
            weaponId = weaponId == null ? "" : weaponId.trim();
            label = label == null ? "" : label.trim();
        }
    }

    /** One launch bay of the ship being fitted, with the wing currently in it. */
    public record BayRow(String slotId, String label, String wingId, String wingName) {

        public BayRow {
            slotId = slotId == null ? "" : slotId.trim();
            label = label == null ? "" : label.trim();
            wingId = wingId == null ? "" : wingId.trim();
            wingName = wingName == null ? "" : wingName.trim();
        }

        public String rowLabel() {
            String fitted = wingId.isEmpty()
                    ? "(empty)" : (wingName.isEmpty() ? wingId : wingName);
            return label + "  ->  " + fitted;
        }
    }

    /** One wing in the wing-picking screen. */
    public record WingRow(String wingId, String label) {

        public WingRow {
            wingId = wingId == null ? "" : wingId.trim();
            label = label == null ? "" : label.trim();
        }
    }

    /** One hullmod in the fit screen. */
    public record ModRow(String modId, String label, boolean on, boolean sMod, boolean sModAllowed) {

        /** Kept for callers that only know the plain install state. */
        public ModRow(String modId, String label, boolean on) {
            this(modId, label, on, false, false);
        }

        public ModRow {
            modId = modId == null ? "" : modId.trim();
            label = label == null ? "" : label.trim();
        }
    }

    /**
     * R11.2: what the scene rows and the counters block need, supplied by the caller each frame.
     * {@code counterLines} are already formatted ({@link CoopSandboxDiagnostics#panelLines()}), and
     * {@code hullLine} is the selected hull's live numbers, so the panel draws and nothing else.
     */
    public record Scene(boolean paused, float timeMult,
                        CoopSandboxControls.SpawnPoint spawnPoint, boolean verbose,
                        List<String> counterLines, String hullLine) {

        /** A scene nobody has told us about: running at 1x, no counters. */
        public static final Scene EMPTY = new Scene(false, CoopSandboxControls.TIME_FULL,
                CoopSandboxControls.SpawnPoint.OWN_SHIP, false, List.of(), "");

        public Scene {
            timeMult = CoopSandboxControls.sanitiseTimeMult(timeMult);
            spawnPoint = spawnPoint == null ? CoopSandboxControls.SpawnPoint.OWN_SHIP : spawnPoint;
            counterLines = counterLines == null ? List.of() : List.copyOf(counterLines);
            hullLine = hullLine == null ? "" : hullLine.trim();
        }
    }

    /**
     * Everything the panel draws, supplied by the caller each frame. Lists are already filtered and
     * ordered; the panel only selects from them. Null lists are treated as empty.
     */
    public record View(List<CoopSandboxHull> hulls, CoopSandboxHull hull,
                       List<CoopSandboxVariants.Choice> variants, String variantId,
                       List<CoopSandboxShip> ships, CoopSandboxShip ship,
                       List<String> factions, List<SlotRow> slots, List<WeaponRow> weapons,
                       List<ModRow> mods, int vents, int caps, String status,
                       List<BayRow> bays, List<WingRow> wings, CoopSandboxOpBudget budget,
                       CoopSandboxFit stockFit, CoopSandboxFit savedFit, Scene scene) {

        /** The R11 view: no scene data, so the scene rows show their defaults. */
        public View(List<CoopSandboxHull> hulls, CoopSandboxHull hull,
                    List<CoopSandboxVariants.Choice> variants, String variantId,
                    List<CoopSandboxShip> ships, CoopSandboxShip ship, List<String> factions,
                    List<SlotRow> slots, List<WeaponRow> weapons, List<ModRow> mods,
                    int vents, int caps, String status) {
            this(hulls, hull, variants, variantId, ships, ship, factions, slots, weapons, mods,
                    vents, caps, status, List.of(), List.of(), CoopSandboxOpBudget.unknown(),
                    CoopSandboxFit.empty(), CoopSandboxFit.empty(), Scene.EMPTY);
        }

        /** Kept for callers that predate the OP budget. */
        public View(List<CoopSandboxHull> hulls, CoopSandboxHull hull,
                    List<CoopSandboxVariants.Choice> variants, String variantId,
                    List<CoopSandboxShip> ships, CoopSandboxShip ship, List<String> factions,
                    List<SlotRow> slots, List<WeaponRow> weapons, List<ModRow> mods,
                    int vents, int caps, String status, List<BayRow> bays, List<WingRow> wings) {
            this(hulls, hull, variants, variantId, ships, ship, factions, slots, weapons, mods,
                    vents, caps, status, bays, wings, CoopSandboxOpBudget.unknown(),
                    CoopSandboxFit.empty(), CoopSandboxFit.empty(), Scene.EMPTY);
        }

        /** Kept for callers that predate the saved-fit reset rows. */
        public View(List<CoopSandboxHull> hulls, CoopSandboxHull hull,
                    List<CoopSandboxVariants.Choice> variants, String variantId,
                    List<CoopSandboxShip> ships, CoopSandboxShip ship, List<String> factions,
                    List<SlotRow> slots, List<WeaponRow> weapons, List<ModRow> mods,
                    int vents, int caps, String status, List<BayRow> bays, List<WingRow> wings,
                    CoopSandboxOpBudget budget) {
            this(hulls, hull, variants, variantId, ships, ship, factions, slots, weapons, mods,
                    vents, caps, status, bays, wings, budget, CoopSandboxFit.empty(),
                    CoopSandboxFit.empty(), Scene.EMPTY);
        }

        /** Kept for the R11.2 fits callers: the scene rows show their defaults. */
        public View(List<CoopSandboxHull> hulls, CoopSandboxHull hull,
                    List<CoopSandboxVariants.Choice> variants, String variantId,
                    List<CoopSandboxShip> ships, CoopSandboxShip ship, List<String> factions,
                    List<SlotRow> slots, List<WeaponRow> weapons, List<ModRow> mods,
                    int vents, int caps, String status, List<BayRow> bays, List<WingRow> wings,
                    CoopSandboxOpBudget budget, CoopSandboxFit stockFit, CoopSandboxFit savedFit) {
            this(hulls, hull, variants, variantId, ships, ship, factions, slots, weapons, mods,
                    vents, caps, status, bays, wings, budget, stockFit, savedFit, Scene.EMPTY);
        }

        /** The R11.2 scene callers: the fit sections show their defaults. */
        public View(List<CoopSandboxHull> hulls, CoopSandboxHull hull,
                    List<CoopSandboxVariants.Choice> variants, String variantId,
                    List<CoopSandboxShip> ships, CoopSandboxShip ship, List<String> factions,
                    List<SlotRow> slots, List<WeaponRow> weapons, List<ModRow> mods,
                    int vents, int caps, String status, Scene scene) {
            this(hulls, hull, variants, variantId, ships, ship, factions, slots, weapons, mods,
                    vents, caps, status, List.of(), List.of(), CoopSandboxOpBudget.unknown(),
                    CoopSandboxFit.empty(), CoopSandboxFit.empty(), scene);
        }

        public View {
            hulls = hulls == null ? List.of() : List.copyOf(hulls);
            variants = variants == null ? List.of() : List.copyOf(variants);
            variantId = variantId == null ? "" : variantId.trim();
            ships = ships == null ? List.of() : List.copyOf(ships);
            factions = factions == null ? List.of() : List.copyOf(factions);
            slots = slots == null ? List.of() : List.copyOf(slots);
            weapons = weapons == null ? List.of() : List.copyOf(weapons);
            mods = mods == null ? List.of() : List.copyOf(mods);
            status = status == null ? "" : status.trim();
            bays = bays == null ? List.of() : List.copyOf(bays);
            wings = wings == null ? List.of() : List.copyOf(wings);
            budget = budget == null ? CoopSandboxOpBudget.unknown() : budget;
            stockFit = stockFit == null ? CoopSandboxFit.empty() : stockFit;
            savedFit = savedFit == null ? CoopSandboxFit.empty() : savedFit;
            scene = scene == null ? Scene.EMPTY : scene;
        }

        /** An empty view, for a panel that has no world yet. */
        public static View empty() {
            return new View(List.of(), null, List.of(), "", List.of(), null, List.of(), List.of(),
                    List.of(), List.of(), 0, 0, "", List.of(), List.of(),
                    CoopSandboxOpBudget.unknown(), CoopSandboxFit.empty(), CoopSandboxFit.empty(),
                    Scene.EMPTY);
        }
    }

    /** One drawn row. Headers and disabled rows are not selectable. */
    public record Row(Rect rect, String label, Action action, boolean selected, boolean header,
                      boolean enabled, boolean toggleOn, int index, boolean warning) {

        public Row {
            label = label == null ? "" : label.trim();
            action = action == null ? Action.NONE : action;
        }
    }

    /** One row before geometry: what it says and what it does. */
    private record Spec(String label, Action action, boolean header, boolean enabled,
                        boolean toggleOn, boolean warning) {

        static Spec header(String text) {
            return new Spec(text, Action.NONE, true, false, false, false);
        }

        static Spec action(String text, Action action) {
            return new Spec(text, action, false, true, false, false);
        }

        static Spec toggle(String text, Action action, boolean on) {
            return new Spec(text, action, false, true, on, false);
        }

        static Spec disabled(String text) {
            return new Spec(text, Action.NONE, false, false, false, false);
        }

        /** A red, unselectable line: the draft breaks a rule the row explains. */
        static Spec warning(String text) {
            return new Spec(text, Action.NONE, false, false, false, true);
        }
    }

    private static final float MAX_W = 1080f;
    private static final float MAX_H = 720f;
    private static final float MARGIN = 18f;
    private static final float HEADER_H = 46f;
    private static final float FOOTER_H = 30f;
    private static final float ROW_H = 22f;
    private static final float PAD = 8f;

    private boolean open;
    private Tab tab = Tab.SPAWN;
    private Screen screen = Screen.LIST;

    private int hullIndex;
    private int variantIndex;
    private long shipId;
    private String pickSlot = "";
    private String pickBay = "";
    private CoopSandboxFit draft = CoopSandboxFit.empty();

    private String search = "";
    private String faction = "";
    private CoopSandboxHull.Size size;

    private int rowIndex;
    private int scroll;
    private float lastWidth = 1280f;
    private float lastHeight = 720f;
    private Rect panelRect = new Rect(0f, 0f, 0f, 0f);
    private List<Spec> specs = List.of();
    private List<Row> rows = List.of();

    /** R11.2: an observer's panel - the same rows, every mutating one greyed out. */
    private boolean readOnly;
    /** R11.2: the hull the observer's camera is on, by net id; -1 means the overview. */
    private int focusNetId = -1;
    /** R11.2: which wave template the "spawn the wave" row uses. */
    private String waveId = "";

    // ---- state ----------------------------------------------------------------------------------

    public boolean isOpen() {
        return open;
    }

    public void open() {
        open = true;
        rowIndex = 0;
        scroll = 0;
    }

    public void close() {
        open = false;
        screen = Screen.LIST;
    }

    public Tab tab() {
        return tab;
    }

    public Screen screen() {
        return screen;
    }

    public String search() {
        return search;
    }

    public String faction() {
        return faction;
    }

    public CoopSandboxHull.Size size() {
        return size;
    }

    /** The filter the caller applies before handing the hull list in. */
    public CoopSandboxFilters filter() {
        return new CoopSandboxFilters(search, size, faction, true, true, false, false);
    }

    public int hullIndex() {
        return hullIndex;
    }

    public int variantIndex() {
        return variantIndex;
    }

    public long shipId() {
        return shipId;
    }

    public String pickSlot() {
        return pickSlot;
    }

    public String pickBay() {
        return pickBay;
    }

    public CoopSandboxFit draftFit() {
        return draft;
    }

    public int rowIndex() {
        return rowIndex;
    }

    public List<Row> rows() {
        return rows;
    }

    public Rect panelRect() {
        return panelRect;
    }

    /** True when this panel is the observer's: it shows everything, but changes nothing. */
    public boolean isReadOnly() {
        return readOnly;
    }

    /**
     * Switches the panel between an observer's copy and a player's. The observer keeps the focus
     * rows and the seat row (taking a hull is how a seat-less guest gets back into the arena) and
     * loses every mutating row; nothing local is changed by the switch itself.
     */
    public void setReadOnly(boolean value) {
        readOnly = value;
    }

    /** The net id of the hull the observer's camera is on, or -1 for the overview. */
    public int focusNetId() {
        return focusNetId;
    }

    /** Sets the observer's focus explicitly; a net id of 0 or less means the overview. */
    public void setFocusNetId(int netId) {
        focusNetId = netId > 0 ? netId : -1;
    }

    /** The wave template the "spawn the wave" row currently names. */
    public String waveId() {
        return waveId;
    }

    /** Switches the tab, resetting the selection to the first row of the new one. */
    public void setTab(Tab value) {
        tab = value == null ? Tab.SPAWN : value;
        screen = Screen.LIST;
        pickSlot = "";
        pickBay = "";
        rowIndex = 0;
        scroll = 0;
    }

    /** Starts the fit tab for one ship, with its current fit as the draft. */
    public void beginFit(CoopSandboxShip ship, CoopSandboxFit currentFit) {
        shipId = ship == null ? 0L : ship.id();
        draft = currentFit == null ? CoopSandboxFit.empty() : currentFit;
        setTab(Tab.FIT);
    }

    /** Ends a fit: the draft is forgotten so the next one starts from the ship's real fit. */
    public void endFit() {
        draft = CoopSandboxFit.empty();
        pickSlot = "";
        pickBay = "";
        screen = Screen.LIST;
    }

    public void replaceDraft(CoopSandboxFit fit) {
        draft = fit == null ? CoopSandboxFit.empty() : fit;
        pickSlot = "";
        pickBay = "";
        screen = Screen.LIST;
        rowIndex = 0;
        scroll = 0;
    }

    /** The panel's selected ship, or null when the id is no longer in the roster. */
    public CoopSandboxShip selectedShip(View view) {
        if (view == null || shipId <= 0) {
            return null;
        }
        for (CoopSandboxShip ship : view.ships()) {
            if (ship.id() == shipId) {
                return ship;
            }
        }
        return null;
    }

    // ---- layout ---------------------------------------------------------------------------------

    /**
     * Lays the panel out for one frame and returns the rows that are visible. The caller renders
     * {@link #rows()} and passes clicks to {@link #onClick}; selection is in {@link #rowIndex()}.
     */
    public List<Row> layout(View view, float width, float height) {
        View value = view == null ? View.empty() : view;
        lastWidth = width > 0f ? width : lastWidth;
        lastHeight = height > 0f ? height : lastHeight;
        float pw = Math.min(MAX_W, Math.max(220f, lastWidth - 2f * MARGIN));
        float ph = Math.min(MAX_H, Math.max(200f, lastHeight - 2f * MARGIN));
        float px = (lastWidth - pw) * 0.5f;
        float py = (lastHeight - ph) * 0.5f;
        panelRect = new Rect(px, py, pw, ph);

        // A tab that acts on a ship starts on the first one; the next frame's view carries its fit.
        if ((tab == Tab.SHIPS || tab == Tab.FIT) && shipId <= 0 && !value.ships().isEmpty()) {
            shipId = value.ships().get(0).id();
        }
        specs = buildSpecs(value);
        if (specs.isEmpty()) {
            rows = List.of();
            return rows;
        }
        rowIndex = Math.max(0, Math.min(rowIndex, specs.size() - 1));
        if (!selectable(rowIndex)) {
            int next = nextSelectable(rowIndex, 1);
            if (next >= 0) {
                rowIndex = next;
            }
        }
        float contentTop = py + ph - HEADER_H - PAD;
        float contentBottom = py + FOOTER_H + PAD;
        int visible = Math.max(1, (int) Math.floor((contentTop - contentBottom) / ROW_H));
        if (rowIndex < scroll) {
            scroll = rowIndex;
        } else if (rowIndex >= scroll + visible) {
            scroll = rowIndex - visible + 1;
        }
        scroll = Math.max(0, Math.min(scroll, Math.max(0, specs.size() - visible)));

        List<Row> out = new ArrayList<>();
        int end = Math.min(specs.size(), scroll + visible);
        for (int i = scroll; i < end; i++) {
            Spec spec = specs.get(i);
            float y = contentTop - (i - scroll + 1) * ROW_H;
            Rect rect = new Rect(px + PAD, y, pw - 2f * PAD, ROW_H - 2f);
            out.add(new Row(rect, spec.label(), spec.action(), i == rowIndex, spec.header(),
                    spec.enabled(), spec.toggleOn(), i, spec.warning()));
        }
        rows = out;
        return rows;
    }

    /** True when the point is inside the panel: the caller consumes clicks that land here. */
    public boolean contains(float x, float y) {
        return open && panelRect.contains(x, y);
    }

    // ---- input ----------------------------------------------------------------------------------

    /**
     * One key press. Printable characters in the spawn tab edit the search, Backspace removes one,
     * Enter activates the selected row, Escape backs out of a screen and then closes the panel.
     */
    public Action onKey(int key, char character, View view) {
        if (!open) {
            return Action.NONE;
        }
        View value = view == null ? View.empty() : view;
        if (specs.isEmpty()) {
            layout(value, lastWidth, lastHeight);
        }
        switch (key) {
            case org.lwjgl.input.Keyboard.KEY_ESCAPE -> {
                if (screen != Screen.LIST) {
                    screen = Screen.LIST;
                    pickSlot = "";
                    pickBay = "";
                    rowIndex = 0;
                    scroll = 0;
                    return Action.NONE;
                }
                if (tab == Tab.FIT) {
                    setTab(Tab.SHIPS);
                    endFit();
                    return Action.NONE;
                }
                close();
                return Action.of(Act.CLOSE);
            }
            case org.lwjgl.input.Keyboard.KEY_TAB -> {
                Tab[] tabs = Tab.values();
                setTab(tabs[(tab.ordinal() + 1) % tabs.length]);
                layout(value, lastWidth, lastHeight);
                return Action.NONE;
            }
            case org.lwjgl.input.Keyboard.KEY_UP -> {
                move(-1);
                return Action.NONE;
            }
            case org.lwjgl.input.Keyboard.KEY_DOWN -> {
                move(1);
                return Action.NONE;
            }
            case org.lwjgl.input.Keyboard.KEY_PRIOR -> {
                move(-visibleCount());
                return Action.NONE;
            }
            case org.lwjgl.input.Keyboard.KEY_NEXT -> {
                move(visibleCount());
                return Action.NONE;
            }
            case org.lwjgl.input.Keyboard.KEY_HOME -> {
                rowIndex = 0;
                move(1);
                return Action.NONE;
            }
            case org.lwjgl.input.Keyboard.KEY_END -> {
                rowIndex = specs.size() - 1;
                move(-1);
                return Action.NONE;
            }
            case org.lwjgl.input.Keyboard.KEY_LEFT -> {
                adjust(-1, value);
                layout(value, lastWidth, lastHeight);
                return Action.NONE;
            }
            case org.lwjgl.input.Keyboard.KEY_RIGHT -> {
                adjust(1, value);
                layout(value, lastWidth, lastHeight);
                return Action.NONE;
            }
            case org.lwjgl.input.Keyboard.KEY_BACK -> {
                if (tab == Tab.SPAWN && !search.isEmpty()) {
                    search = search.substring(0, search.length() - 1);
                    resetSpawnSelection();
                }
                return Action.NONE;
            }
            case org.lwjgl.input.Keyboard.KEY_RETURN -> {
                return activateSelected(value);
            }
            default -> {
                if (tab == Tab.SPAWN && character >= 32 && character <= 126) {
                    search = search + character;
                    resetSpawnSelection();
                }
                return Action.NONE;
            }
        }
    }

    /** One left click at UI coordinates. Returns the action the row under the point asks for. */
    public Action onClick(float x, float y, View view) {
        if (!open) {
            return Action.NONE;
        }
        View value = view == null ? View.empty() : view;
        if (specs.isEmpty()) {
            layout(value, lastWidth, lastHeight);
        }
        for (Row row : rows) {
            if (!row.rect().contains(x, y) || row.header() || !row.enabled()) {
                continue;
            }
            rowIndex = row.index();
            return perform(row.action(), value);
        }
        return Action.NONE;
    }

    private Action activateSelected(View view) {
        if (rowIndex < 0 || rowIndex >= specs.size()) {
            return Action.NONE;
        }
        Spec spec = specs.get(rowIndex);
        if (!spec.enabled() || spec.header()) {
            return Action.NONE;
        }
        return perform(spec.action(), view);
    }

    /** Applies one row action, returning the engine action the caller must run (or NONE). */
    private Action perform(Action action, View view) {
        if (action == null || action.isNone()) {
            return Action.NONE;
        }
        if (readOnly && !allowedWhileReadOnly(action.act())) {
            // An observer's panel is read-only even if a click slips past a greyed row: the rule is
            // enforced here, not only in the label.
            return Action.NONE;
        }
        switch (action.act()) {
            case SELECT_HULL -> {
                hullIndex = Math.max(0, action.index());
                variantIndex = 0;
                return Action.NONE;
            }
            case SELECT_VARIANT -> {
                variantIndex = Math.max(0, action.index());
                return Action.NONE;
            }
            case SELECT_SHIP -> {
                shipId = action.shipId();
                return Action.NONE;
            }
            case SELECT_SLOT -> {
                pickSlot = action.text();
                screen = Screen.WEAPONS;
                rowIndex = 0;
                scroll = 0;
                return Action.NONE;
            }
            case SELECT_BAY -> {
                pickBay = action.text();
                screen = Screen.WINGS;
                rowIndex = 0;
                scroll = 0;
                return Action.NONE;
            }
            case PICK_WING -> {
                if (!pickBay.isEmpty()) {
                    draft = draft.withWing(pickBay, action.text());
                }
                screen = Screen.LIST;
                rowIndex = 0;
                scroll = 0;
                return Action.NONE;
            }
            case CLEAR_WING -> {
                if (!pickBay.isEmpty()) {
                    draft = draft.withWing(pickBay, "");
                }
                screen = Screen.LIST;
                return Action.NONE;
            }
            case PICK_WEAPON -> {
                if (!pickSlot.isEmpty()) {
                    draft = action.text().isEmpty() ? draft.withWeapon(pickSlot, "")
                            : draft.withWeapon(pickSlot, action.text());
                }
                screen = Screen.LIST;
                rowIndex = 0;
                scroll = 0;
                return Action.NONE;
            }
            case CLEAR_SLOT -> {
                if (!pickSlot.isEmpty()) {
                    draft = draft.withWeapon(pickSlot, "");
                }
                screen = Screen.LIST;
                return Action.NONE;
            }
            case CYCLE_SLOT_GROUP -> {
                if (!pickSlot.isEmpty()) {
                    draft = draft.withGroup(pickSlot, CoopSandboxWeaponGroups.nextGroup(
                            draft.groupNumberOf(pickSlot)));
                }
                return Action.NONE;
            }
            case CYCLE_GROUP_TYPE -> {
                if (!pickSlot.isEmpty()) {
                    int group = draft.groupNumberOf(pickSlot);
                    draft = draft.withGroup(pickSlot, group,
                            CoopSandboxWeaponGroups.nextType(draft.groupType(group)),
                            draft.groupAutofire(group));
                }
                return Action.NONE;
            }
            case TOGGLE_GROUP_AUTOFIRE -> {
                if (!pickSlot.isEmpty()) {
                    int group = draft.groupNumberOf(pickSlot);
                    draft = draft.withGroup(pickSlot, group, draft.groupType(group),
                            !draft.groupAutofire(group));
                }
                return Action.NONE;
            }
            case TOGGLE_MOD -> {
                if (!action.text().isEmpty()) {
                    draft = draft.withHullMod(action.text(), !draft.hasHullMod(action.text()));
                }
                return Action.NONE;
            }
            case TOGGLE_SMOD -> {
                if (!action.text().isEmpty()) {
                    draft = draft.withSMod(action.text(), !draft.hasSMod(action.text()));
                }
                return Action.NONE;
            }
            case VENTS_MINUS -> {
                draft = draft.withVents(draft.vents() - 1);
                return Action.NONE;
            }
            case VENTS_PLUS -> {
                draft = draft.withVents(draft.vents() + 1);
                return Action.NONE;
            }
            case CAPS_MINUS -> {
                draft = draft.withCaps(draft.caps() - 1);
                return Action.NONE;
            }
            case CAPS_PLUS -> {
                draft = draft.withCaps(draft.caps() + 1);
                return Action.NONE;
            }
            case BACK -> {
                if (screen != Screen.LIST) {
                    screen = Screen.LIST;
                    pickSlot = "";
                    pickBay = "";
                    rowIndex = 0;
                } else {
                    setTab(Tab.SHIPS);
                    endFit();
                }
                return Action.NONE;
            }
            case CYCLE_SIZE -> {
                size = CoopSandboxFilters.nextSize(size);
                resetSpawnSelection();
                return Action.NONE;
            }
            case CYCLE_FACTION -> {
                faction = CoopSandboxFilters.nextFaction(faction,
                        view == null ? List.of() : view.factions());
                resetSpawnSelection();
                return Action.NONE;
            }
            case CLOSE -> {
                close();
                return action;
            }
            case RESET_STOCK -> {
                draft = view.stockFit();
                return Action.NONE;
            }
            case RESET_SAVED -> {
                draft = view.savedFit();
                return Action.NONE;
            }
            // R11.2: the scene and hull-control rows change the arena, so the caller runs them;
            // the panel's own state only moves for the wave template and the observer's focus.
            case WAVE_NEXT -> {
                waveId = CoopSandboxPresets.nextWaveId(waveId);
                return Action.NONE;
            }
            case FOCUS_NEXT -> {
                return focusStep(1, view);
            }
            case FOCUS_PREV -> {
                return focusStep(-1, view);
            }
            case FOCUS_OFF -> {
                focusNetId = -1;
                return action;
            }
            default -> {
                return action;
            }
        }
    }

    /**
     * R11.2: which actions an observer may take. Everything that reads, selects, closes, copies the
     * report - and the camera focus and taking a seat, which is how a seat-less guest gets back into
     * the arena - is allowed; spawning, fitting, killing, teams, the scene and the fit edits are not.
     */
    private static boolean allowedWhileReadOnly(Act act) {
        return switch (act) {
            case NONE, SELECT_HULL, SELECT_VARIANT, SELECT_SHIP, SELECT_SLOT, BACK, CLOSE,
                 COPY_REPORT, SEAT, FOCUS_NEXT, FOCUS_PREV, FOCUS_OFF, CYCLE_SIZE, CYCLE_FACTION ->
                    true;
            default -> false;
        };
    }

    /** One step of the observer's camera through the roster, wrapping; -1 is the overview. */
    private Action focusStep(int step, View view) {
        List<CoopSandboxShip> ships = new ArrayList<>();
        if (view != null) {
            for (CoopSandboxShip ship : view.ships()) {
                if (ship.netId() > 0) {
                    // A hull the stream has not named yet cannot be looked at: the camera moves by
                    // net id, and 0 is the overview.
                    ships.add(ship);
                }
            }
        }
        int current = -1;
        for (int i = 0; i < ships.size(); i++) {
            if (ships.get(i).netId() == focusNetId) {
                current = i;
                break;
            }
        }
        int next = CoopSandboxControls.nextFocusIndex(current, ships.size(), step);
        focusNetId = next < 0 ? -1 : ships.get(next).netId();
        return Action.of(step > 0 ? Act.FOCUS_NEXT : Act.FOCUS_PREV);
    }

    private void move(int delta) {
        int next = nextSelectable(rowIndex, delta);
        if (next >= 0) {
            rowIndex = next;
        }
    }

    private int nextSelectable(int from, int delta) {
        if (specs.isEmpty() || delta == 0) {
            return -1;
        }
        int index = from;
        for (int step = 0; step < specs.size(); step++) {
            index += delta;
            if (index < 0 || index >= specs.size()) {
                return -1;
            }
            if (selectable(index)) {
                return index;
            }
        }
        return -1;
    }

    private int visibleCount() {
        return rows.isEmpty() ? 1 : Math.max(1, rows.size());
    }

    private boolean selectable(int index) {
        if (index < 0 || index >= specs.size()) {
            return false;
        }
        Spec spec = specs.get(index);
        return spec.enabled() && !spec.header();
    }

    /**
     * Left/Right on the selected row: steps a vent/capacitor count in the fit tab and cycles the
     * variant in the spawn tab. Everywhere else it does nothing.
     */
    private void adjust(int delta, View view) {
        if (rowIndex < 0 || rowIndex >= specs.size()) {
            return;
        }
        Spec spec = specs.get(rowIndex);
        if (spec.action() == null || spec.action().isNone()) {
            if (tab == Tab.SPAWN) {
                variantIndex = CoopSandboxVariants.cycle(view.variants(), variantIndex, delta);
            }
            return;
        }
        switch (spec.action().act()) {
            case VENTS_MINUS, VENTS_PLUS -> draft = draft.withVents(draft.vents() + delta);
            case CAPS_MINUS, CAPS_PLUS -> draft = draft.withCaps(draft.caps() + delta);
            case SELECT_SLOT -> {
                // Left/Right on a slot row moves it between firing groups; Enter opens its weapons.
                String slot = spec.action().text();
                if (!slot.isEmpty() && delta != 0) {
                    int next = spec.action().index() + delta;
                    draft = draft.withGroup(slot, CoopSandboxFit.MIN_GROUP
                            + Math.floorMod(next, CoopSandboxFit.MAX_GROUP));
                }
            }
            default -> {
                if (tab == Tab.SPAWN) {
                    variantIndex = CoopSandboxVariants.cycle(view.variants(), variantIndex, delta);
                }
            }
        }
    }

    private void resetSpawnSelection() {
        hullIndex = 0;
        variantIndex = 0;
        rowIndex = 0;
        scroll = 0;
    }

    // ---- specs ----------------------------------------------------------------------------------

    private List<Spec> buildSpecs(View view) {
        return switch (tab) {
            case SPAWN -> spawnSpecs(view);
            case SHIPS -> shipSpecs(view);
            case FIT -> fitSpecs(view);
            case SCENE -> sceneSpecs(view);
        };
    }

    /** R11.2: a row that changes the arena, or the same row greyed out for an observer. */
    private Spec mutating(String text, Action action) {
        return readOnly ? Spec.disabled(text) : Spec.action(text, action);
    }

    /** R11.2: a toggle that changes the arena, or the same row greyed out for an observer. */
    private Spec mutatingToggle(String text, Action action, boolean on) {
        return readOnly ? Spec.disabled(text) : Spec.toggle(text, action, on);
    }

    private List<Spec> spawnSpecs(View view) {
        List<Spec> out = new ArrayList<>();
        out.add(Spec.header("Filters"));
        out.add(Spec.action("[Size: " + (size == null ? "All" : size.shortLabel()) + "]",
                Action.of(Act.CYCLE_SIZE)));
        out.add(Spec.action("[Faction: " + factionLabel() + "]", Action.of(Act.CYCLE_FACTION)));
        out.add(Spec.action("[Search: " + (search.isEmpty() ? "(type to filter)" : search) + "]",
                Action.NONE));
        out.add(Spec.header("Hulls (" + view.hulls().size() + ")"));
        if (view.hulls().isEmpty()) {
            out.add(Spec.disabled("(no hull matches the filter)"));
        } else {
            if (hullIndex >= view.hulls().size()) {
                hullIndex = 0;
            }
            for (int i = 0; i < view.hulls().size(); i++) {
                CoopSandboxHull hull = view.hulls().get(i);
                String mark = i == hullIndex ? "[X] " : "[ ] ";
                out.add(Spec.action(mark + hull.label(),
                        new Action(Act.SELECT_HULL, 0L, i, hull.hullId())));
            }
        }
        out.add(Spec.header("Variants (" + view.variants().size() + ")"));
        if (view.variants().isEmpty()) {
            out.add(Spec.disabled("(no variant - the empty hull will be used)"));
        } else {
            if (variantIndex >= view.variants().size()) {
                variantIndex = 0;
            }
            for (int i = 0; i < view.variants().size(); i++) {
                CoopSandboxVariants.Choice choice = view.variants().get(i);
                String mark = i == variantIndex ? "[X] " : "[ ] ";
                out.add(Spec.action(mark + choice.rowLabel(),
                        new Action(Act.SELECT_VARIANT, 0L, i, choice.variantId())));
            }
        }
        out.add(Spec.header("Actions"));
        out.add(Spec.action("Spawn the selected hull", Action.of(Act.SPAWN)));
        out.add(Spec.action("Spawn a copy of my flagship", Action.of(Act.SPAWN_FLAGSHIP)));
        out.add(Spec.action("Close", Action.of(Act.CLOSE)));
        return out;
    }

    private List<Spec> shipSpecs(View view) {
        List<Spec> out = new ArrayList<>();
        out.add(Spec.header("Sandbox ships (" + view.ships().size() + ")"));
        if (view.ships().isEmpty()) {
            out.add(Spec.disabled("(no hulls yet - spawn one on the Spawn tab)"));
        }
        CoopSandboxShip selected = selectedShip(view);
        if (selected == null && shipId > 0) {
            shipId = 0L;
        }
        for (CoopSandboxShip ship : view.ships()) {
            String mark = ship.id() == shipId ? "[X] " : "[ ] ";
            String state = CoopSandboxControls.teamLabel(ship.team())
                    + (ship.aiEnabled() ? "" : ", AI off")
                    + (ship.frozen() ? ", frozen" : "")
                    + (ship.invulnerable() ? ", invuln" : "")
                    + (ship.isSeated() ? ", flown by " + shortName(ship.seatPlayerId()) : "");
            String net = ship.isLive() ? " #" + ship.netId() : "";
            out.add(Spec.action(mark + ship.name() + net + " (" + state + ")",
                    new Action(Act.SELECT_SHIP, ship.id(), 0, "")));
        }
        out.add(Spec.header("Actions"));
        if (selected == null) {
            out.add(Spec.disabled("(select a ship above to act on it)"));
            out.add(mutating("Remove the newest unseated hull", Action.of(Act.REMOVE_LAST)));
            out.add(mutating("Remove every unseated hull", Action.of(Act.REMOVE_ALL)));
            out.add(Spec.action("Copy the sandbox report", Action.of(Act.COPY_REPORT)));
            out.add(mutating("End the sandbox (back to the campaign)",
                    Action.of(Act.END_SANDBOX)));
            out.add(Spec.action("Close", Action.of(Act.CLOSE)));
            return out;
        }
        if (!view.scene().hullLine().isEmpty()) {
            out.add(Spec.header(view.scene().hullLine()));
        }
        if (selected.isSeated()) {
            out.add(mutating("Leave this seat",
                    new Action(Act.RELEASE_SEAT, selected.id(), 0, "")));
        } else if (selected.team() == CoopSandboxShip.TEAM_PLAYER) {
            // Taking a hull is the observer's way back into the arena, so it survives read-only.
            out.add(Spec.action("Take this ship", new Action(Act.SEAT, selected.id(), 0, "")));
        } else {
            out.add(Spec.disabled("(an enemy hull - turn it ally before taking it)"));
        }
        out.add(Spec.header("Hull controls"));
        out.add(mutating("Teleport to the cursor",
                new Action(Act.TELEPORT_TO_CURSOR, selected.id(), 0, "")));
        out.add(mutating("Turn 90 degrees", new Action(Act.ROTATE_90, selected.id(), 0, "")));
        out.add(mutating("Turn 180 degrees", new Action(Act.ROTATE_180, selected.id(), 0, "")));
        out.add(mutating("Clone beside it", new Action(Act.CLONE, selected.id(), 0, "")));
        out.add(mutating("Kill it (explode)", new Action(Act.KILL, selected.id(), 0, "")));
        out.add(mutating("Hull -10%", new Action(Act.HP_DOWN, selected.id(), 0, "")));
        out.add(mutating("Hull +10%", new Action(Act.HP_UP, selected.id(), 0, "")));
        out.add(mutating("Set hull 100%", new Action(Act.HP_FULL, selected.id(), 0, "")));
        out.add(mutating("Set hull 50%", new Action(Act.HP_HALF, selected.id(), 0, "")));
        out.add(mutating("Flux 0%", new Action(Act.FLUX_ZERO, selected.id(), 0, "")));
        out.add(mutating("Flux 50%", new Action(Act.FLUX_HALF, selected.id(), 0, "")));
        out.add(mutating("Flux 100%", new Action(Act.FLUX_FULL, selected.id(), 0, "")));
        out.add(mutating("CR 100%", new Action(Act.CR_FULL, selected.id(), 0, "")));
        out.add(mutating("CR 50%", new Action(Act.CR_HALF, selected.id(), 0, "")));
        out.add(mutating("CR 0%", new Action(Act.CR_ZERO, selected.id(), 0, "")));
        out.add(mutatingToggle((selected.invulnerable() ? "[X] " : "[ ] ") + "Invulnerable",
                new Action(Act.TOGGLE_INVULN, selected.id(), 0, ""), selected.invulnerable()));
        out.add(mutatingToggle((selected.frozen() ? "[X] " : "[ ] ") + "Frozen",
                new Action(Act.TOGGLE_FREEZE, selected.id(), 0, ""), selected.frozen()));
        out.add(Spec.header("Team"));
        out.add(mutatingToggle((selected.team() == CoopSandboxShip.TEAM_PLAYER ? "[X] " : "[ ] ")
                        + "Ally",
                new Action(Act.TEAM_ALLY, selected.id(), 0, ""),
                selected.team() == CoopSandboxShip.TEAM_PLAYER));
        out.add(mutatingToggle((selected.isEnemy() ? "[X] " : "[ ] ") + "Enemy",
                new Action(Act.TEAM_ENEMY, selected.id(), 0, ""), selected.isEnemy()));
        out.add(mutatingToggle((selected.isNeutral() ? "[X] " : "[ ] ") + "Neutral",
                new Action(Act.TEAM_NEUTRAL, selected.id(), 0, ""), selected.isNeutral()));
        out.add(Spec.header("Other"));
        out.add(mutatingToggle("AI: " + (selected.aiEnabled() ? "on" : "off"),
                new Action(Act.TOGGLE_AI, selected.id(), 0, ""), selected.aiEnabled()));
        out.add(mutating("Refit this ship...", new Action(Act.OPEN_FIT, selected.id(), 0, "")));
        out.add(mutating("Remove this ship", new Action(Act.REMOVE_SHIP, selected.id(), 0, "")));
        out.add(mutating("Remove the newest unseated hull", Action.of(Act.REMOVE_LAST)));
        out.add(mutating("Remove every unseated hull", Action.of(Act.REMOVE_ALL)));
        out.addAll(focusSpecs(view));
        out.add(Spec.action("Copy the sandbox report", Action.of(Act.COPY_REPORT)));
        out.add(mutating("End the sandbox (back to the campaign)",
                Action.of(Act.END_SANDBOX)));
        out.add(Spec.action("Close", Action.of(Act.CLOSE)));
        return out;
    }

    /**
     * R11.2: the observer's camera rows. They are the observer's whole job, so they are the one
     * group that stays enabled when the panel is read-only; a pilot gets them too (peeking at a
     * target before switching to it is the same action).
     */
    private List<Spec> focusSpecs(View view) {
        List<Spec> out = new ArrayList<>();
        out.add(Spec.header("Camera focus"));
        String current = focusNetId <= 0 ? "the overview" : "hull #" + focusNetId;
        out.add(Spec.disabled("now: " + current));
        out.add(Spec.action("Focus the next hull", Action.of(Act.FOCUS_NEXT)));
        out.add(Spec.action("Focus the previous hull", Action.of(Act.FOCUS_PREV)));
        if (focusNetId > 0) {
            out.add(Spec.action("Back to the overview", Action.of(Act.FOCUS_OFF)));
        }
        return out;
    }

    /**
     * R11.2: the scene tab. Pause, speed, where hulls spawn, waves, the eight presets and the
     * session counters - the whole "drive the arena" surface in one list, so a test is a handful
     * of rows rather than a walk between tabs.
     */
    private List<Spec> sceneSpecs(View view) {
        Scene scene = view.scene();
        List<Spec> out = new ArrayList<>();
        out.add(Spec.header("Scene"));
        out.add(mutatingToggle("Pause the arena: " + (scene.paused() ? "paused" : "running"),
                Action.of(Act.TOGGLE_PAUSE), scene.paused()));
        out.add(mutating("Time: " + CoopSandboxControls.timeLabel(scene.timeMult())
                + "  (Enter to cycle 1x / 0.5x / 0.25x)", Action.of(Act.TIME_CYCLE)));
        out.add(Spec.header("Spawn point"));
        out.add(spawnPointRow("At the cursor", CoopSandboxControls.SpawnPoint.CURSOR, scene,
                Act.SPAWN_AT_CURSOR));
        out.add(spawnPointRow("Next to my ship", CoopSandboxControls.SpawnPoint.OWN_SHIP, scene,
                Act.SPAWN_AT_SHIP));
        out.add(spawnPointRow("On the line of battle", CoopSandboxControls.SpawnPoint.LINE, scene,
                Act.SPAWN_ON_LINE));
        out.add(Spec.header("Arena"));
        out.add(mutating("Clear every unseated hull", Action.of(Act.CLEAR_ALL)));
        out.add(mutating("Reset the arena (base pair)", Action.of(Act.RESET_ARENA)));
        String waveLabel = waveLabel();
        out.add(mutating("Wave: " + waveLabel + "  (Enter for the next template)",
                Action.of(Act.WAVE_NEXT)));
        out.add(mutating("Spawn that wave", Action.of(Act.WAVE)));
        out.add(Spec.header("Feature presets"));
        for (CoopSandboxPresets.Blueprint preset : CoopSandboxPresets.presets()) {
            out.add(mutating(preset.label() + " - " + preset.hint(),
                    new Action(Act.PRESET, 0L, 0, preset.id())));
        }
        out.add(Spec.header("Diagnostics"));
        for (String line : scene.counterLines()) {
            out.add(Spec.disabled(line));
        }
        out.add(mutatingToggle("Detailed log for this session: "
                        + (scene.verbose() ? "on" : "off"),
                Action.of(Act.TOGGLE_VERBOSE), scene.verbose()));
        out.add(Spec.action("Copy the sandbox report", Action.of(Act.COPY_REPORT)));
        out.addAll(focusSpecs(view));
        out.add(Spec.action("Close", Action.of(Act.CLOSE)));
        return out;
    }

    /** One spawn-point row: {@code [X] at the cursor}, or greyed out for an observer. */
    private Spec spawnPointRow(String label, CoopSandboxControls.SpawnPoint point, Scene scene,
                               Act act) {
        String text = (scene.spawnPoint() == point ? "[X] " : "[ ] ") + label;
        return mutating(text, Action.of(act));
    }

    private String waveLabel() {
        CoopSandboxPresets.Blueprint wave = CoopSandboxPresets.waveById(waveId);
        if (wave == null) {
            wave = CoopSandboxPresets.waves().isEmpty() ? null : CoopSandboxPresets.waves().get(0);
        }
        return wave == null ? "(none)" : wave.label();
    }

    private List<Spec> fitSpecs(View view) {
        List<Spec> out = new ArrayList<>();
        CoopSandboxShip ship = selectedShip(view);
        if (screen == Screen.WINGS) {
            out.add(Spec.header("Wings for bay " + pickBay));
            out.add(Spec.action("Clear this bay", new Action(Act.CLEAR_WING, 0L, 0, pickBay)));
            if (view.wings().isEmpty()) {
                out.add(Spec.disabled("(no compatible wing)"));
            }
            for (WingRow row : view.wings()) {
                out.add(Spec.action(row.label(), new Action(Act.PICK_WING, 0L, 0, row.wingId())));
            }
            out.add(Spec.action("Back to the fit", Action.of(Act.BACK)));
            return out;
        }
        if (screen == Screen.WEAPONS) {
            out.add(Spec.header("Weapons for slot " + pickSlot));
            CoopSandboxFit.Group group = draft.groupOf(pickSlot);
            out.add(Spec.action("[Group: " + group.group() + " of " + CoopSandboxFit.MAX_GROUP
                            + "]  (Enter cycles 1-5)",
                    new Action(Act.CYCLE_SLOT_GROUP, 0L, 0, pickSlot)));
            out.add(Spec.action("[Type: " + (group.isAlternating() ? "alternating" : "linked")
                            + "]  (Enter flips)",
                    new Action(Act.CYCLE_GROUP_TYPE, 0L, 0, pickSlot)));
            out.add(Spec.action("[Autofire: " + (group.autofire() ? "on" : "off") + "]",
                    new Action(Act.TOGGLE_GROUP_AUTOFIRE, 0L, 0, pickSlot)));
            out.add(Spec.action("Clear this slot", new Action(Act.CLEAR_SLOT, 0L, 0, pickSlot)));
            if (view.weapons().isEmpty()) {
                out.add(Spec.disabled("(no compatible weapon)"));
            }
            for (WeaponRow row : view.weapons()) {
                String mark = row.fitted() ? "[X] " : "[ ] ";
                out.add(Spec.action(mark + row.label(),
                        new Action(Act.PICK_WEAPON, 0L, 0, row.weaponId())));
            }
            out.add(Spec.action("Back to the fit", Action.of(Act.BACK)));
            return out;
        }
        if (ship == null) {
            out.add(Spec.header("No ship selected"));
            out.add(Spec.disabled("(go back and select a ship on the Ships tab)"));
            out.add(Spec.action("Back to ships", Action.of(Act.BACK)));
            return out;
        }
        out.add(Spec.header("Fit: " + ship.name()));
        out.add(Spec.header("Weapons (" + view.slots().size() + " slots)"));
        if (view.slots().isEmpty()) {
            out.add(Spec.disabled("(this hull has no fittable weapon slot)"));
        }
        for (SlotRow slot : view.slots()) {
            out.add(Spec.action(slot.rowLabel(),
                    new Action(Act.SELECT_SLOT, 0L, slot.group() - 1, slot.slotId())));
        }
        out.add(Spec.disabled("Left/Right on a slot moves it between firing groups 1-5"));
        out.add(Spec.header("Hullmods (" + view.mods().size() + ")"));
        if (view.mods().isEmpty()) {
            out.add(Spec.disabled("(none offered for this hull)"));
        }
        for (ModRow mod : view.mods()) {
            out.add(Spec.toggle((mod.on() ? "[X] " : "[ ] ") + mod.label(),
                    new Action(Act.TOGGLE_MOD, 0L, 0, mod.modId()), mod.on()));
        }
        out.add(Spec.header("S-mods (built-in)"));
        boolean anySMod = false;
        for (ModRow mod : view.mods()) {
            if (!mod.sModAllowed() || (!mod.on() && !mod.sMod())) {
                continue;
            }
            anySMod = true;
            out.add(Spec.toggle((mod.sMod() ? "[X] S: " : "[ ] S: ") + mod.label(),
                    new Action(Act.TOGGLE_SMOD, 0L, 0, mod.modId()), mod.sMod()));
        }
        if (!anySMod) {
            out.add(Spec.disabled("(install a hullmod to build it in)"));
        }
        out.add(Spec.header("Fighter wings (" + view.bays().size() + ")"));
        if (view.bays().isEmpty()) {
            out.add(Spec.disabled("(this hull has no launch bay)"));
        }
        for (BayRow bay : view.bays()) {
            out.add(Spec.action(bay.rowLabel(),
                    new Action(Act.SELECT_BAY, 0L, 0, bay.slotId())));
        }
        out.add(Spec.header("Ordnance points"));
        if (view.budget().over()) {
            out.add(Spec.warning(view.budget().label()
                    + " - a fit over OP cannot be applied or saved"));
        } else {
            out.add(Spec.disabled(view.budget().label()));
        }
        out.add(Spec.header("Flux"));
        out.add(Spec.action("Vents: " + view.vents() + "  (Enter +1, Left/Right -/+)",
                new Action(Act.VENTS_PLUS, 0L, 0, "")));
        out.add(Spec.action("Capacitors: " + view.caps() + "  (Enter +1, Left/Right -/+)",
                new Action(Act.CAPS_PLUS, 0L, 0, "")));
        out.add(Spec.header("Actions"));
        if (view.budget().over()) {
            out.add(Spec.disabled("Apply this fit (over OP by " + view.budget().overBy() + ")"));
            out.add(Spec.disabled("Save this fit as a variant (over OP)"));
        } else {
            out.add(Spec.action("Apply this fit", new Action(Act.APPLY_FIT, ship.id(), 0, "")));
            out.add(Spec.action("Save this fit as a variant",
                    new Action(Act.SAVE_FIT, ship.id(), 0, "")));
        }
        out.add(Spec.header("Copy a fit from"));
        boolean anySource = false;
        for (CoopSandboxShip other : view.ships()) {
            if (other.id() == ship.id()) {
                continue;
            }
            anySource = true;
            out.add(Spec.action("Copy from " + other.name(),
                    new Action(Act.COPY_FIT, other.id(), 0, "")));
        }
        if (!anySource) {
            out.add(Spec.disabled("(no other hull to copy from)"));
        }
        out.add(Spec.header("Reset"));
        out.add(Spec.action("Reset to the stock fit", Action.of(Act.RESET_STOCK)));
        if (!view.savedFit().isEmpty()) {
            out.add(Spec.action("Reset to the saved fit", Action.of(Act.RESET_SAVED)));
        }
        out.add(Spec.action("Back to ships", Action.of(Act.BACK)));
        out.add(Spec.action("Close", Action.of(Act.CLOSE)));
        return out;
    }

    private String factionLabel() {
        if (faction.isEmpty()) {
            return "All";
        }
        String value = faction.replace('_', ' ').trim();
        if (value.isEmpty()) {
            return "All";
        }
        return Character.toUpperCase(value.charAt(0)) + value.substring(1);
    }

    private static String shortName(String playerId) {
        String value = playerId == null ? "" : playerId.trim();
        if (value.length() <= 12) {
            return value;
        }
        return value.substring(0, 12) + "...";
    }

    // ---- colours for the renderer ---------------------------------------------------------------

    /** Row background for the renderer: selected, warning, header or plain. */
    public static Color rowFill(Row row) {
        if (row.selected()) {
            return new Color(28, 78, 112, 235);
        }
        if (row.warning()) {
            return new Color(122, 30, 30, 235);
        }
        if (row.header()) {
            return new Color(12, 24, 36, 225);
        }
        return new Color(8, 16, 26, 205);
    }
}
