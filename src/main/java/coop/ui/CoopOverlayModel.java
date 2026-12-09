package coop.ui;

import org.lwjgl.input.Keyboard;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * R13: the pure model behind {@link CoopOverlayHud} — the translucent co-op panel that replaces the
 * mod's modal screens with a HUD layer over a world that keeps ticking.
 *
 * <p><b>Everything here is data.</b> No engine call, no GL, no clock: tabs, rows, rectangles,
 * selection, and the key/click transitions between them. {@link CoopOverlayHud} owns the font, the
 * colours and the listener registration; this class owns what is on screen and what a key does. That
 * split is what makes "Esc closes", "a disabled row cannot be chosen" and "the bottom buttons clear
 * the status rows" unit tests instead of things a tester has to notice in a live game.
 *
 * <p><b>Non-modal by construction.</b> The model knows nothing about pausing and cannot pause: there
 * is no engine reference to pause with. While {@link #isOpen()} it consumes exactly the keys
 * {@link #handleKey(int)} claims (arrows, Tab, 1-5, Enter, Esc) and exactly the clicks that land
 * inside its own rectangles; every other event is not ours and is left for the world. When closed,
 * {@link #handleKey(int)} returns {@code false} for every key — control is back with the game.
 *
 * <p><b>Hit testing is in UI units, and only in UI units.</b> {@link #hitTest(float, float)} takes the
 * same coordinates the panel is drawn in (origin bottom-left, y up, UI scale already applied by
 * {@link CoopUiScale#toUi}). It must not be handed pixels: dividing an already-UI-space mouse reading
 * by {@code getScreenScaleMult()} a second time is the exact defect that made the PING button dead at
 * any UI scale above 1 (see {@link CoopUiScale}).
 *
 * <p><b>Geometry.</b> The panel is docked to the bottom edge, centred, and its single primary button
 * (and every other control on the footer) lives in the strip below {@code y = 60} — the line where
 * {@link CoopLinkHud} starts stacking its status rows, which grow upward from {@code y = 60} and
 * would otherwise be drawn over a clickable button in a bottom corner. The tests assert the strip,
 * not just this sentence.
 *
 * <p><b>One primary per tab.</b> Exactly one {@link Row} of a tab carries {@link Row#primary()}; it is
 * rendered in the footer as the orange button and the rest are the neutral list. A tab the parent
 * feeds several primaries is normalised to the first (see {@link #setRows}) rather than drawing two
 * orange controls, because "the obvious next action" must be unambiguous.
 */
public final class CoopOverlayModel {

    // ---- geometry: every number is a multiple of the 8 px grid -------------------------------

    /** The grid every inset and gap is a multiple of (same token as {@link CoopUiTheme#GRID}). */
    public static final float GRID = 8f;
    /** Gap from the screen's left/right edge to the panel when the screen is narrower than the panel. */
    public static final float SCREEN_MARGIN_X = 24f;
    /** Gap from the screen's bottom edge to the panel's bottom edge. */
    public static final float PANEL_BOTTOM = 8f;
    /** R13 live test: the panel is anchored to the TOP edge, clear of the campaign's bottom strip. */
    public static final float PANEL_TOP_MARGIN = 8f;
    /** Narrowest the panel may get on a small screen. */
    public static final float PANEL_MIN_WIDTH = 400f;
    /** Widest the panel ever gets: past this the map is more interesting than the list. */
    public static final float PANEL_MAX_WIDTH = 640f;
    /**
     * Strip kept clear at each side edge on a narrow screen. The bottom-right corner already holds
     * the {@code ПИНГ} button (8 px margin plus its label), and two click targets that overlap are a
     * click the player cannot make: the centred panel gives up width before it reaches that corner.
     */
    public static final float CORNER_GUARD = 100f;
    /** Inset inside the panel, on all four sides. */
    public static final float PAD = 16f;
    /** Header strip holding the title and the close box. */
    public static final float TITLE_H = 24f;
    /** The close box's square side. */
    public static final float CLOSE_W = 24f;
    /** Tab strip height. */
    public static final float TAB_H = 32f;
    /** One list row's height. */
    public static final float ROW_H = 32f;
    /** Gap between two list rows. */
    public static final float ROW_GAP = 8f;
    /** The primary button's height. Its top edge is what the status-row test measures. */
    public static final float PRIMARY_H = 32f;
    /** The primary button's width; narrower panels shrink it, never grow it. */
    public static final float PRIMARY_W = 220f;
    /** Gap from the header to the tab strip. */
    public static final float GAP_TITLE_TABS = GRID;
    /** Gap from the tab strip to the first list row. */
    public static final float GAP_TABS_ROWS = GRID * 2f;
    /** Gap from the last list row to the footer. */
    public static final float GAP_ROWS_FOOTER = GRID * 2f;
    /** Horizontal inset of a row's label from the row's own edge. */
    public static final float ROW_PAD_X = 12f;
    /** How many list rows the panel can ever show; more rows than this are simply not drawn. */
    public static final int MAX_LIST_ROWS = 7;

    /**
     * The first y, measured from the screen's bottom edge, that {@link CoopLinkHud} uses for its
     * status column. Every button on this panel's footer must stay below it — the panel is a HUD
     * layer and must not put a click target under a live status line.
     */
    public static final float STATUS_ROWS_Y = CoopLinkHud.BOTTOM_OFFSET;

    // ---- keys: the wire format of an input event, so nothing here needs a translation table ------

    public static final int KEY_UP = Keyboard.KEY_UP;
    public static final int KEY_DOWN = Keyboard.KEY_DOWN;
    public static final int KEY_LEFT = Keyboard.KEY_LEFT;
    public static final int KEY_RIGHT = Keyboard.KEY_RIGHT;
    public static final int KEY_TAB = Keyboard.KEY_TAB;
    public static final int KEY_ENTER = Keyboard.KEY_RETURN;
    public static final int KEY_NUMPAD_ENTER = Keyboard.KEY_NUMPADENTER;
    public static final int KEY_ESCAPE = Keyboard.KEY_ESCAPE;

    /**
     * The five tabs, in the roadmap's order. Russian is the shipped default and English is second;
     * {@link #label(boolean)} is the only thing the HUD asks.
     */
    public enum Tab {
        PARTNER("Партнёр", "Partner"),
        TRADE("Обмен", "Trade"),
        PLAYERS("Игроки", "Players"),
        OPTIONS("Опции", "Options"),
        MARK("Метка", "Mark");

        private final String labelRu;
        private final String labelEn;

        Tab(String labelRu, String labelEn) {
            this.labelRu = labelRu;
            this.labelEn = labelEn;
        }

        public String labelRu() {
            return labelRu;
        }

        public String labelEn() {
            return labelEn;
        }

        /** @param russian true for the RU label, false for the EN one */
        public String label(boolean russian) {
            return russian ? labelRu : labelEn;
        }

        /** 1-based number drawn in front of the label and the digit key that selects this tab. */
        public int number() {
            return ordinal() + 1;
        }
    }

    /**
     * One thing a tab offers.
     *
     * @param id       stable action id the parent switches on, e.g. {@code mark.partner}; never blank
     * @param labelRu  Russian label, drawn first because RU is the shipped default
     * @param labelEn  English label
     * @param enabled  false renders the row dimmed and makes it unselectable and unclickable
     * @param primary  true for the tab's single orange footer button; at most one per tab
     * @param hint     short, language-neutral suffix — a key name ({@code F10}), a role ({@code host}),
     *                 or empty. Deliberately not a sentence: a hint that needs translating belongs in
     *                 the label instead.
     */
    public record Row(String id, String labelRu, String labelEn, boolean enabled, boolean primary,
                      String hint) {

        public Row {
            id = id == null ? "" : id.trim();
            labelRu = labelRu == null ? "" : labelRu.trim();
            labelEn = labelEn == null ? "" : labelEn.trim();
            hint = hint == null ? "" : hint.trim();
        }

        /** @param russian true for the RU label, false for the EN one */
        public String label(boolean russian) {
            return russian ? labelRu : labelEn;
        }

        /** True when the row can be drawn and clicked at all: an id is what an action needs. */
        public boolean usable() {
            return !id.isEmpty();
        }
    }

    /** A rectangle in UI coordinates: origin bottom-left, y up, {@code y + h} is the TOP edge. */
    public record Rect(float x, float y, float w, float h) {

        public float right() {
            return x + w;
        }

        public float top() {
            return y + h;
        }

        /** Inclusive containment: an edge pixel is a hit, which is what a click at a border expects. */
        public boolean contains(float px, float py) {
            return px >= x && px <= x + w && py >= y && py <= y + h;
        }

        /** True when the two rectangles share more than an edge. */
        public boolean overlaps(Rect other) {
            return other != null
                    && x < other.right() - 0.01f && other.x < right() - 0.01f
                    && y < other.top() - 0.01f && other.y < top() - 0.01f;
        }

        public boolean inside(Rect outer) {
            return outer != null
                    && x >= outer.x() - 0.01f && y >= outer.y() - 0.01f
                    && right() <= outer.right() + 0.01f && top() <= outer.top() + 0.01f;
        }
    }

    /** What a point is on. {@link #PANEL} is the panel's own empty space, which still swallows clicks. */
    public enum HitKind {
        /** Not on the panel: the world's event, left alone. */
        NONE,
        /** Inside the panel but on no control: consumed, so the map never gets a move order. */
        PANEL,
        TAB,
        ROW,
        PRIMARY,
        CLOSE
    }

    /**
     * The answer to "what is under this point".
     *
     * @param kind  what was hit
     * @param tab   the tab the hit belongs to, or null for {@link HitKind#NONE}/{@link HitKind#CLOSE}
     * @param rowId the row's action id for {@link HitKind#ROW}/{@link HitKind#PRIMARY}, else null
     */
    public record Hit(HitKind kind, Tab tab, String rowId) {

        /** The one shared "nobody's click" answer. */
        public static final Hit NONE = new Hit(HitKind.NONE, null, null);
    }

    /**
     * The panel's rectangles for one screen size. Pure output of {@link #layoutFor}: every field is
     * input to the renderer and to {@link #hitTest}, so "what was drawn" and "what was clicked" are
     * the same numbers.
     *
     * @param rowSlots fixed row slots, top-down; a tab with fewer rows uses a prefix of this list
     * @param rowTop   the top edge of the first row slot, i.e. the bottom of the tab strip's gap
     */
    public record Layout(Rect panel, Rect title, Rect close, Rect hint, Rect primary,
                         List<Rect> tabs, List<Rect> rowSlots, float rowTop) {

        public Layout {
            tabs = tabs == null ? List.of() : List.copyOf(tabs);
            rowSlots = rowSlots == null ? List.of() : List.copyOf(rowSlots);
        }

        /** The slot for row {@code index}, or null when the panel has no such slot. */
        public Rect slot(int index) {
            return index >= 0 && index < rowSlots.size() ? rowSlots.get(index) : null;
        }

        /** How many list rows fit at this screen size. */
        public int visibleListRows() {
            return rowSlots.size();
        }
    }

    // ---- state ---------------------------------------------------------------------------------

    private final Map<Tab, List<Row>> rowsByTab = new EnumMap<>(Tab.class);
    /** Index into {@link #selectableRows(Tab)}; -1 means "nothing highlighted". */
    private final Map<Tab, Integer> selectionByTab = new EnumMap<>(Tab.class);

    private boolean open;
    private Tab activeTab = Tab.PARTNER;
    /** The action the last Enter/click fired, waiting for {@link #pollAction()}. Null when idle. */
    private String firedAction;

    private float screenWidth = 1920f;
    private float screenHeight = 1080f;
    private Layout layout;

    public CoopOverlayModel() {
        rowsByTab.putAll(defaultRows());
        for (Tab tab : Tab.values()) {
            selectionByTab.put(tab, firstEnabled(selectableRows(tab)));
        }
        relayout();
    }

    // ---- lifecycle -----------------------------------------------------------------------------

    public boolean isOpen() {
        return open;
    }

    /** Opens (or keeps open) the panel and makes sure a row is highlighted. */
    public void open() {
        open = true;
        if (selectedRow() == null) {
            selectionByTab.put(activeTab, firstEnabled(selectableRows(activeTab)));
        }
    }

    /** Closes the panel and drops any action nobody polled: a stale action must not fire later. */
    public void close() {
        open = false;
        firedAction = null;
    }

    /** @return the new open state */
    public boolean toggle() {
        if (open) {
            close();
        } else {
            open();
        }
        return open;
    }

    // ---- tabs ----------------------------------------------------------------------------------

    public Tab activeTab() {
        return activeTab;
    }

    /** Switches tab and re-seeds the highlight for it; a tab with no enabled row highlights none. */
    public void setActiveTab(Tab tab) {
        activeTab = Objects.requireNonNullElse(tab, Tab.PARTNER);
        Integer selected = selectionByTab.get(activeTab);
        if (selected == null || selected < 0 || selected >= selectableRows(activeTab).size()) {
            selectionByTab.put(activeTab, firstEnabled(selectableRows(activeTab)));
        }
        relayout();
    }

    /** Next tab, wrapping {@code Метка -> Партнёр}. */
    public Tab nextTab() {
        Tab[] all = Tab.values();
        setActiveTab(all[(activeTab.ordinal() + 1) % all.length]);
        return activeTab;
    }

    /** Previous tab, wrapping {@code Партнёр -> Метка}. */
    public Tab previousTab() {
        Tab[] all = Tab.values();
        setActiveTab(all[(activeTab.ordinal() + all.length - 1) % all.length]);
        return activeTab;
    }

    // ---- rows ----------------------------------------------------------------------------------

    /** Every row of {@code tab} in declaration order, primary included. Immutable. */
    public List<Row> rows(Tab tab) {
        return rowsByTab.getOrDefault(tab == null ? activeTab : tab, List.of());
    }

    /** Rows the active tab, as {@link #rows(Tab)} but for the tab on screen. */
    public List<Row> rows() {
        return rows(activeTab);
    }

    /**
     * Replaces a tab's rows — how the parent feeds live data (the party list, host-only controls).
     *
     * <p>Normalised, never rejected: blank-id rows are dropped, and if more than one row claims
     * {@link Row#primary()} the first keeps it and the rest are demoted, so the footer can never draw
     * two orange buttons. The highlight is then clamped to the new list.
     */
    public void setRows(Tab tab, List<Row> newRows) {
        Tab target = tab == null ? activeTab : tab;
        List<Row> copy = new ArrayList<>();
        boolean primaryTaken = false;
        if (newRows != null) {
            for (Row row : newRows) {
                if (row == null || !row.usable()) {
                    continue;
                }
                boolean primary = row.primary();
                if (primary && primaryTaken) {
                    primary = false;
                }
                primaryTaken |= primary;
                copy.add(primary == row.primary()
                        ? row
                        : new Row(row.id(), row.labelRu(), row.labelEn(), row.enabled(), false, row.hint()));
            }
        }
        rowsByTab.put(target, List.copyOf(copy));
        selectionByTab.put(target, firstEnabled(selectableRows(target)));
        relayout();
    }

    /** The neutral list rows: everything but the primary, in declaration order. */
    public List<Row> listRows(Tab tab) {
        List<Row> out = new ArrayList<>();
        Tab target = tab == null ? activeTab : tab;
        for (Row row : rows(target)) {
            if (!row.primary()) {
                out.add(row);
            }
        }
        return List.copyOf(out);
    }

    /** The tab's single orange footer button, or null when the tab declares none. */
    public Row primaryRow(Tab tab) {
        for (Row row : rows(tab)) {
            if (row.primary()) {
                return row;
            }
        }
        return null;
    }

    /** What the highlight can land on: the neutral rows top-down, then the primary at the bottom. */
    public List<Row> selectableRows(Tab tab) {
        Tab target = tab == null ? activeTab : tab;
        List<Row> out = new ArrayList<>(listRows(target));
        Row primary = primaryRow(target);
        if (primary != null) {
            out.add(primary);
        }
        return List.copyOf(out);
    }

    /** The row list actually drawn at the current screen size (a prefix of {@link #listRows}). */
    public List<Row> visibleListRows(Tab tab) {
        List<Row> list = listRows(tab);
        int fits = Math.min(list.size(), layout.visibleListRows());
        return List.copyOf(list.subList(0, Math.max(0, fits)));
    }

    // ---- selection -----------------------------------------------------------------------------

    /** Index of the highlight inside {@link #selectableRows(Tab)}; -1 when nothing is highlighted. */
    public int selectedIndex() {
        return selectedIndex(activeTab);
    }

    /** @see #selectedIndex() */
    public int selectedIndex(Tab tab) {
        Tab target = tab == null ? activeTab : tab;
        int index = selectionByTab.getOrDefault(target, -1);
        return index >= 0 && index < selectableRows(target).size() ? index : -1;
    }

    /** The highlighted row, or null. Never a disabled row: navigation steps over those. */
    public Row selectedRow() {
        int index = selectedIndex();
        return index < 0 ? null : selectableRows(activeTab).get(index);
    }

    /**
     * The action id the player is pointing at, which is what Enter would fire — the current
     * highlight, not what was fired. Null when the tab has no enabled row. A disabled row can never
     * be returned here, because {@link #moveSelection} and {@link #setRows} only ever land on
     * enabled ones.
     */
    public String selectedActionId() {
        Row row = selectedRow();
        return row == null || !row.enabled() ? null : row.id();
    }

    /**
     * Moves the highlight by {@code delta} rows (negative is up), skipping disabled rows and
     * wrapping at both ends. From "nothing highlighted" it starts at the first (or last) enabled row.
     *
     * <p>A jump larger than the list wraps, and a list with no enabled row at all ends up with no
     * highlight rather than a highlight on a row the player cannot use.
     */
    public void moveSelection(int delta) {
        List<Row> selectable = selectableRows(activeTab);
        int size = selectable.size();
        if (size == 0 || delta == 0) {
            selectionByTab.put(activeTab, -1);
            return;
        }
        int step = delta > 0 ? 1 : -1;
        int steps = Math.abs(delta);
        int index = selectedIndex();
        for (int taken = 0; taken < steps; taken++) {
            int next = index;
            boolean found = false;
            for (int tries = 0; tries < size; tries++) {
                next = next < 0
                        ? (step > 0 ? 0 : size - 1)
                        : Math.floorMod(next + step, size);
                if (selectable.get(next).enabled()) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                selectionByTab.put(activeTab, -1);
                return;
            }
            index = next;
        }
        selectionByTab.put(activeTab, index);
    }

    // ---- actions -------------------------------------------------------------------------------

    /** Fires the highlighted row (Enter). Does nothing when it is missing or disabled. */
    public boolean activateSelected() {
        Row row = selectedRow();
        if (row == null || !row.enabled()) {
            return false;
        }
        firedAction = row.id();
        return true;
    }

    /**
     * The action fired since the last call, and clears it — poll semantics, so one Enter is one
     * action even when the caller runs the read on a 100 ms tick and the key was pressed once.
     *
     * @return the action id, or null when nothing was fired
     */
    public String pollAction() {
        String action = firedAction;
        firedAction = null;
        return action;
    }

    // ---- input ---------------------------------------------------------------------------------

    /**
     * True when {@link #handleKey(int)} would consume this key — the membership list, with no state
     * change. The guest's input blocker needs exactly this answer without pressing anything (see
     * {@code CoopCampaignInputBlocker}), so the two can never disagree about which keys are the
     * panel's.
     */
    public boolean claimsKey(int keyCode) {
        if (!open) {
            return false;
        }
        if (keyCode == KEY_ESCAPE || keyCode == KEY_UP || keyCode == KEY_DOWN || keyCode == KEY_LEFT
                || keyCode == KEY_RIGHT || keyCode == KEY_TAB || keyCode == KEY_ENTER
                || keyCode == KEY_NUMPAD_ENTER) {
            return true;
        }
        for (Tab tab : Tab.values()) {
            if (keyCode == Keyboard.KEY_1 + tab.ordinal()) {
                return true;
            }
        }
        return false;
    }

    /**
     * One key press, in {@code InputEventAPI.getEventValue()} codes.
     *
     * <p>Consumed (returns true) only while open: Esc closes, arrows move the highlight, left/right
     * and Tab walk the tabs, 1-5 jump to one, Enter fires the highlight. Everything else — the
     * movement keys the fleet uses, the map keys — is <em>not</em> consumed, which is what makes the
     * panel non-modal: the world keeps taking its own input while the panel is up.
     *
     * <p>Esc is checked first and always closes, whether or not a row is highlighted, whether or not
     * the tab has any rows. That is the spectator window's lesson: a screen whose close key depends on
     * some other state is a screen a player can get stuck behind.
     */
    public boolean handleKey(int keyCode) {
        if (!claimsKey(keyCode)) {
            return false;
        }
        if (keyCode == KEY_ESCAPE) {
            close();
        } else if (keyCode == KEY_UP) {
            moveSelection(-1);
        } else if (keyCode == KEY_DOWN) {
            moveSelection(1);
        } else if (keyCode == KEY_LEFT) {
            previousTab();
        } else if (keyCode == KEY_RIGHT || keyCode == KEY_TAB) {
            nextTab();
        } else if (keyCode == KEY_ENTER || keyCode == KEY_NUMPAD_ENTER) {
            activateSelected();
        } else {
            setActiveTab(Tab.values()[keyCode - Keyboard.KEY_1]);
        }
        return true;
    }

    /**
     * One click at a point in UI units.
     *
     * @return true when the click belonged to the panel and its caller must consume the event. A
     *         click outside the panel is <b>not</b> consumed: the world under the overlay stays
     *         clickable, which is the whole point of a non-modal HUD layer.
     */
    public boolean clickAt(float uiX, float uiY) {
        if (!open) {
            return false;
        }
        Hit hit = hitTest(uiX, uiY);
        switch (hit.kind()) {
            case NONE:
                return false;
            case CLOSE:
                close();
                return true;
            case TAB:
                if (hit.tab() != null) {
                    setActiveTab(hit.tab());
                }
                return true;
            case ROW:
            case PRIMARY:
                selectAction(hit.rowId());
                return true;
            case PANEL:
            default:
                return true;
        }
    }

    /** Highlights {@code rowId} and fires it when enabled; a disabled row is never fired. */
    private void selectAction(String rowId) {
        if (rowId == null || rowId.isEmpty()) {
            return;
        }
        List<Row> selectable = selectableRows(activeTab);
        for (int i = 0; i < selectable.size(); i++) {
            Row row = selectable.get(i);
            if (!row.id().equals(rowId)) {
                continue;
            }
            if (!row.enabled()) {
                return;
            }
            selectionByTab.put(activeTab, i);
            firedAction = row.id();
            return;
        }
    }

    /**
     * What is under a point, in UI units. Pure and total: outside every rectangle it answers
     * {@link Hit#NONE} and the caller leaves the event alone.
     */
    public Hit hitTest(float uiX, float uiY) {
        Layout l = layout;
        if (l.close().contains(uiX, uiY)) {
            return new Hit(HitKind.CLOSE, null, null);
        }
        for (int i = 0; i < l.tabs().size(); i++) {
            if (l.tabs().get(i).contains(uiX, uiY)) {
                return new Hit(HitKind.TAB, Tab.values()[i], null);
            }
        }
        List<Row> visible = visibleListRows(activeTab);
        for (int i = 0; i < visible.size(); i++) {
            Rect slot = l.slot(i);
            if (slot != null && slot.contains(uiX, uiY)) {
                return new Hit(HitKind.ROW, activeTab, visible.get(i).id());
            }
        }
        Row primary = primaryRow(activeTab);
        if (primary != null && l.primary().contains(uiX, uiY)) {
            return new Hit(HitKind.PRIMARY, activeTab, primary.id());
        }
        if (l.panel().contains(uiX, uiY)) {
            return new Hit(HitKind.PANEL, activeTab, null);
        }
        return Hit.NONE;
    }

    /** True when the point is anywhere on the panel — the test the input path uses to swallow. */
    public boolean isPointOnPanel(float uiX, float uiY) {
        return layout.panel().contains(uiX, uiY);
    }

    // ---- layout --------------------------------------------------------------------------------

    /** The rectangles in force. Never null: the constructor lays out at 1920x1080. */
    public Layout layout() {
        return layout;
    }

    /** Recomputes the rectangles for a screen size. Cheap arithmetic; call it every render frame. */
    public void layout(float screenWidth, float screenHeight) {
        this.screenWidth = Math.max(1f, screenWidth);
        this.screenHeight = Math.max(1f, screenHeight);
        relayout();
    }

    /** Re-lays out at the last known screen size for the active tab's current row count. */
    private void relayout() {
        this.layout = layoutFor(screenWidth, screenHeight, listRows(activeTab).size());
    }

    /**
     * The panel's rectangles for a screen size. Pure and static, so a test can state the geometry of
     * any resolution without owning a model.
     *
     * <p>The panel is centred horizontally and docked {@link #PANEL_BOTTOM} above the bottom edge;
     * the footer (the primary button and the hint beside it) is the bottom-most strip, which is what
     * keeps every button at or below {@link #STATUS_ROWS_Y}. The row area shrinks — never the footer —
     * when the screen is too short for the full {@link #MAX_LIST_ROWS}.
     */
    public static Layout layoutFor(float screenWidth, float screenHeight) {
        return layoutFor(screenWidth, screenHeight, MAX_LIST_ROWS);
    }

    /**
     * The same layout for a tab that wants {@code wantedListRows} row slots — the panel hugs its
     * content instead of reserving every slot, so a three-row tab is not drawn with four empty rows
     * above its footer while a live party list still grows the panel. The screen's height still wins:
     * fewer slots than asked for is fine, a footer under the status rows is not.
     *
     * @param wantedListRows how many rows the active tab would like; negative counts as none
     */
    public static Layout layoutFor(float screenWidth, float screenHeight, int wantedListRows) {
        float availableWidth = Math.max(1f, screenWidth) - SCREEN_MARGIN_X * 2f;
        float width = Math.min(PANEL_MAX_WIDTH, Math.max(PANEL_MIN_WIDTH, availableWidth));
        width = Math.min(width, Math.max(160f, availableWidth));
        // Never wide enough to reach a bottom corner: the PING button lives on the right one.
        width = Math.max(160f, Math.min(width, Math.max(1f, screenWidth) - CORNER_GUARD * 2f));
        float x = Math.round((Math.max(1f, screenWidth) - width) * 0.5f);

        float aboveRows = PAD + TITLE_H + GAP_TITLE_TABS + TAB_H + GAP_TABS_ROWS
                + GAP_ROWS_FOOTER + PRIMARY_H + PAD;
        // Room is measured from the TOP margin down to just above the campaign's status strip: the
        // panel is anchored up there now, and a short screen must lose row slots, not overlap the HUD.
        float roomForRows = Math.max(0f, screenHeight - (STATUS_ROWS_Y + PANEL_TOP_MARGIN) - aboveRows);
        int wanted = Math.max(0, Math.min(MAX_LIST_ROWS, wantedListRows));
        int slots = (int) Math.floor((roomForRows + ROW_GAP) / (ROW_H + ROW_GAP));
        slots = Math.max(0, Math.min(wanted, slots));
        float rowsHeight = slots == 0 ? 0f : slots * ROW_H + (slots - 1) * ROW_GAP;

        float height = aboveRows + rowsHeight;
        // R13 live test: the panel sat at the BOTTOM and covered the fleet status rows and the ping
        // button. It is anchored to the TOP of the screen now, so the campaign's own bottom strip
        // stays readable; the clamp keeps a very short screen from pushing it off the edge.
        float panelY = Math.max(STATUS_ROWS_Y + PANEL_TOP_MARGIN, screenHeight - PANEL_TOP_MARGIN - height);
        float panelTop = panelY + height;

        float titleY = panelTop - PAD - TITLE_H;
        Rect title = new Rect(x + PAD, titleY, Math.max(0f, width - PAD * 2f - CLOSE_W - GRID), TITLE_H);
        Rect close = new Rect(x + width - PAD - CLOSE_W, titleY + (TITLE_H - CLOSE_W) * 0.5f,
                CLOSE_W, CLOSE_W);

        float innerLeft = x + PAD;
        float innerWidth = Math.max(0f, width - PAD * 2f);
        float tabsY = titleY - GAP_TITLE_TABS - TAB_H;
        float tabWidth = innerWidth / Tab.values().length;
        List<Rect> tabs = new ArrayList<>(Tab.values().length);
        for (int i = 0; i < Tab.values().length; i++) {
            float tabX = innerLeft + tabWidth * i;
            float w = i == Tab.values().length - 1 ? innerLeft + innerWidth - tabX : tabWidth;
            tabs.add(new Rect(tabX, tabsY, w, TAB_H));
        }

        float rowTop = tabsY - GAP_TABS_ROWS;
        List<Rect> rowSlots = new ArrayList<>(slots);
        for (int i = 0; i < slots; i++) {
            rowSlots.add(new Rect(innerLeft, rowTop - (i + 1) * ROW_H - i * ROW_GAP, innerWidth, ROW_H));
        }

        float primaryY = panelY + PAD;
        float primaryWidth = Math.min(PRIMARY_W, innerWidth);
        Rect primary = new Rect(innerLeft, primaryY, primaryWidth, PRIMARY_H);
        float hintX = primary.right() + GRID * 2f;
        Rect hint = new Rect(hintX, primaryY, Math.max(0f, innerLeft + innerWidth - hintX), PRIMARY_H);

        return new Layout(new Rect(x, panelY, width, height), title, close, hint, primary,
                tabs, rowSlots, rowTop);
    }

    // ---- defaults ------------------------------------------------------------------------------

    /** The first index of an enabled row in {@code rows}, or -1. */
    private static int firstEnabled(List<Row> rows) {
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).enabled()) {
                return i;
            }
        }
        return -1;
    }

    /**
     * The rows the panel opens with: the actions R13's tabs exist for, and nothing else. The parent
     * replaces any of these wholesale through {@link #setRows} once it can answer for the session
     * (a party list, a host-only control), which is why the ids are the contract and the labels are
     * only a placeholder.
     */
    static Map<Tab, List<Row>> defaultRows() {
        Map<Tab, List<Row>> rows = new EnumMap<>(Tab.class);
        rows.put(Tab.PARTNER, List.of(
                new Row("partner.where", "Где напарник", "Where is partner", true, false, ""),
                new Row("partner.fleet", "Флот напарника", "Partner fleet", true, false, "F9"),
                new Row("partner.dialog", "Окно диалога напарника", "Partner dialog window", true,
                        false, "F6"),
                new Row("partner.mark", "Метка напарнику", "Mark for partner", true, true, "F10")));
        rows.put(Tab.TRADE, List.of(
                new Row("trade.open", "Открыть обмен", "Open trade", true, false, ""),
                new Row("trade.credits", "Передать кредиты", "Send credits", true, false, ""),
                new Row("trade.history", "История сделок", "Trade history", true, false, ""),
                new Row("trade.offer", "Предложить обмен", "Offer a trade", true, true, "")));
        rows.put(Tab.PLAYERS, List.of(
                new Row("players.roster", "Кто в сессии", "Who is in the session", true, false, ""),
                new Row("players.follow", "Лететь за напарником", "Follow partner", true, false, ""),
                // Host-only, and the model has no session to ask: the parent enables it for a host.
                new Row("players.kick", "Исключить игрока", "Kick a player", false, false, "host"),
                new Row("players.invite", "Пригласить в сессию", "Invite to session", true, true, "")));
        rows.put(Tab.OPTIONS, List.of(
                new Row("options.language", "Язык: RU / EN", "Language: EN / RU", true, false, ""),
                new Row("options.hud", "Строка HUD", "HUD line", true, false, ""),
                new Row("options.session", "Сессия (Intel)", "Session (Intel)", true, false, ""),
                new Row("options.page", "Все опции", "All options", true, true, "")));
        rows.put(Tab.MARK, List.of(
                new Row("mark.here", "Метка под курсором", "Mark under the cursor", true, false, ""),
                new Row("mark.clear", "Снять метку", "Clear the mark", true, false, ""),
                new Row("mark.log", "COOP-MARK в лог", "COOP-MARK in the log", true, false, "F11"),
                new Row("mark.partner", "Метка напарнику", "Mark for partner", true, true, "F10")));
        return rows;
    }
}
