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

    /** The three things a sandbox player does: make a hull, use a hull, fit a hull. */
    public enum Tab {
        SPAWN,
        SHIPS,
        FIT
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
        END_SANDBOX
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
     * Everything the panel draws, supplied by the caller each frame. Lists are already filtered and
     * ordered; the panel only selects from them. Null lists are treated as empty.
     */
    public record View(List<CoopSandboxHull> hulls, CoopSandboxHull hull,
                       List<CoopSandboxVariants.Choice> variants, String variantId,
                       List<CoopSandboxShip> ships, CoopSandboxShip ship,
                       List<String> factions, List<SlotRow> slots, List<WeaponRow> weapons,
                       List<ModRow> mods, int vents, int caps, String status,
                       List<BayRow> bays, List<WingRow> wings, CoopSandboxOpBudget budget,
                       CoopSandboxFit stockFit, CoopSandboxFit savedFit) {

        /** Kept for callers that predate the fighter-wing section. */
        public View(List<CoopSandboxHull> hulls, CoopSandboxHull hull,
                    List<CoopSandboxVariants.Choice> variants, String variantId,
                    List<CoopSandboxShip> ships, CoopSandboxShip ship, List<String> factions,
                    List<SlotRow> slots, List<WeaponRow> weapons, List<ModRow> mods,
                    int vents, int caps, String status) {
            this(hulls, hull, variants, variantId, ships, ship, factions, slots, weapons, mods,
                    vents, caps, status, List.of(), List.of(), CoopSandboxOpBudget.unknown(),
                    CoopSandboxFit.empty(), CoopSandboxFit.empty());
        }

        /** Kept for callers that predate the OP budget. */
        public View(List<CoopSandboxHull> hulls, CoopSandboxHull hull,
                    List<CoopSandboxVariants.Choice> variants, String variantId,
                    List<CoopSandboxShip> ships, CoopSandboxShip ship, List<String> factions,
                    List<SlotRow> slots, List<WeaponRow> weapons, List<ModRow> mods,
                    int vents, int caps, String status, List<BayRow> bays, List<WingRow> wings) {
            this(hulls, hull, variants, variantId, ships, ship, factions, slots, weapons, mods,
                    vents, caps, status, bays, wings, CoopSandboxOpBudget.unknown(),
                    CoopSandboxFit.empty(), CoopSandboxFit.empty());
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
                    CoopSandboxFit.empty());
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
        }

        /** An empty view, for a panel that has no world yet. */
        public static View empty() {
            return new View(List.of(), null, List.of(), "", List.of(), null, List.of(), List.of(),
                    List.of(), List.of(), 0, 0, "", List.of(), List.of(),
                    CoopSandboxOpBudget.unknown(), CoopSandboxFit.empty(), CoopSandboxFit.empty());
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
        if (tab != Tab.SPAWN && shipId <= 0 && !value.ships().isEmpty()) {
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
            default -> {
                return action;
            }
        }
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
        };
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
            String state = (ship.isEnemy() ? "enemy" : "ally")
                    + (ship.aiEnabled() ? "" : ", AI off")
                    + (ship.isSeated() ? ", flown by " + shortName(ship.seatPlayerId()) : "");
            String net = ship.isLive() ? " #" + ship.netId() : "";
            out.add(Spec.action(mark + ship.name() + net + " (" + state + ")",
                    new Action(Act.SELECT_SHIP, ship.id(), 0, "")));
        }
        out.add(Spec.header("Actions"));
        if (selected == null) {
            out.add(Spec.disabled("(select a ship above to act on it)"));
            out.add(Spec.action("Remove the newest unseated hull", Action.of(Act.REMOVE_LAST)));
            out.add(Spec.action("Remove every unseated hull", Action.of(Act.REMOVE_ALL)));
            out.add(Spec.action("Copy the sandbox report", Action.of(Act.COPY_REPORT)));
            out.add(Spec.action("End the sandbox (back to the campaign)",
                    Action.of(Act.END_SANDBOX)));
            out.add(Spec.action("Close", Action.of(Act.CLOSE)));
            return out;
        }
        if (selected.isSeated()) {
            out.add(Spec.action("Leave this seat",
                    new Action(Act.RELEASE_SEAT, selected.id(), 0, "")));
        } else if (selected.team() == CoopSandboxShip.TEAM_PLAYER) {
            out.add(Spec.action("Take this ship", new Action(Act.SEAT, selected.id(), 0, "")));
        } else {
            out.add(Spec.disabled("(enemy hull - turn it ally before taking it)"));
        }
        out.add(Spec.toggle("AI: " + (selected.aiEnabled() ? "on" : "off"),
                new Action(Act.TOGGLE_AI, selected.id(), 0, ""), selected.aiEnabled()));
        out.add(Spec.toggle("Team: " + (selected.isEnemy() ? "enemy" : "ally"),
                new Action(Act.TOGGLE_TEAM, selected.id(), 0, ""), selected.isEnemy()));
        out.add(Spec.action("Refit this ship...", new Action(Act.OPEN_FIT, selected.id(), 0, "")));
        out.add(Spec.action("Remove this ship", new Action(Act.REMOVE_SHIP, selected.id(), 0, "")));
        out.add(Spec.action("Remove the newest unseated hull", Action.of(Act.REMOVE_LAST)));
        out.add(Spec.action("Remove every unseated hull", Action.of(Act.REMOVE_ALL)));
        out.add(Spec.action("Copy the sandbox report", Action.of(Act.COPY_REPORT)));
        out.add(Spec.action("End the sandbox (back to the campaign)",
                Action.of(Act.END_SANDBOX)));
        out.add(Spec.action("Close", Action.of(Act.CLOSE)));
        return out;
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
