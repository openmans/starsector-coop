package coop.ui;

/**
 * Pixel grid for the two in-game co-op surfaces: the title screen {@code CO-OP} card and the
 * Host / Join window.
 *
 * <p>Every rectangle is expressed in <strong>card-local</strong> coordinates with {@code y}
 * measured from the card's bottom edge, which is the space both the panel's {@code inBL} origin
 * and the raw-GL chrome use; the overlay maps a rectangle onto a widget with
 * {@code inTL(x, cardH - y - h)}. Keeping the numbers here (instead of inline in the builder)
 * means the geometry is testable headlessly and the card's fill, the widgets and the labels
 * cannot drift apart.
 */
public final class CoopUiLayout {

    private static final float PX = CoopUiTheme.MODAL_PAD_X;
    private static final float INNER_W = CoopUiTheme.MODAL_W - CoopUiTheme.MODAL_PAD_X * 2f;

    /** Rounded-up-to-nothing rectangle helper; also the unit geometry is asserted in. */
    public record Rect(float x, float y, float w, float h) {
        public float right() {
            return x + w;
        }

        public float top() {
            return y + h;
        }

        public boolean inside(Rect outer) {
            return x >= outer.x() - 0.01f && y >= outer.y() - 0.01f
                    && right() <= outer.right() + 0.01f && top() <= outer.top() + 0.01f;
        }

        public boolean overlaps(Rect other) {
            return x < other.right() - 0.01f && other.x() < right() - 0.01f
                    && y < other.top() - 0.01f && other.y() < top() - 0.01f;
        }
    }

    /** One labelled form row: the label above, the field, and an optional helper button to its right. */
    public record Row(Rect label, Rect field, Rect helper) {
        public boolean hasHelper() {
            return helper != null;
        }
    }

    /** A row split into two columns (port + password). */
    public record Pair(Row left, Row right) {
    }

    private CoopUiLayout() {
    }

    // ------------------------------------------------------------------ title screen card

    /** Bottom-left placement of the {@code CO-OP} card, 24 px from both screen edges. */
    public static Rect dock(float screenW, float screenH) {
        float w = Math.min(CoopUiTheme.DOCK_W, Math.max(160f, screenW - CoopUiTheme.DOCK_MARGIN * 2f));
        float h = Math.min(CoopUiTheme.DOCK_H, Math.max(120f, screenH - CoopUiTheme.DOCK_MARGIN * 2f));
        return new Rect(CoopUiTheme.DOCK_MARGIN, CoopUiTheme.DOCK_MARGIN, w, h);
    }

    /** {@code CO-OP} wordmark, top-left of the card. */
    public static Rect dockHeader() {
        return new Rect(CoopUiTheme.DOCK_PAD, CoopUiTheme.DOCK_H - CoopUiTheme.DOCK_PAD - CoopUiTheme.DOCK_HEADER_H,
                CoopUiTheme.DOCK_W - CoopUiTheme.DOCK_PAD * 2f, CoopUiTheme.DOCK_HEADER_H);
    }

    /** Right-aligned status text; its right edge stops 6 px short of the dot. */
    public static Rect dockStatus() {
        return new Rect(CoopUiTheme.DOCK_PAD,
                CoopUiTheme.DOCK_H - CoopUiTheme.DOCK_PAD - CoopUiTheme.DOCK_HEADER_H,
                CoopUiTheme.DOCK_W - CoopUiTheme.DOCK_PAD * 2f - 7f - 6f, CoopUiTheme.DOCK_HEADER_H);
    }

    /** 7 px status dot at the card's top-right corner. */
    public static Rect dockDot() {
        float x = CoopUiTheme.DOCK_W - CoopUiTheme.DOCK_PAD - 7f;
        float y = CoopUiTheme.DOCK_H - CoopUiTheme.DOCK_PAD - CoopUiTheme.DOCK_HEADER_H + 5f;
        return new Rect(x, y, 7f, 7f);
    }

    /** One of the two information lines ({@code Игрок: …} / {@code Режим: …}). */
    public static Rect dockInfo(int index) {
        float w = CoopUiTheme.DOCK_W - CoopUiTheme.DOCK_PAD * 2f;
        if (index == 0) {
            return new Rect(CoopUiTheme.DOCK_PAD, 131f, w, CoopUiTheme.DOCK_INFO_H);
        }
        return new Rect(CoopUiTheme.DOCK_PAD, 114f, w, CoopUiTheme.DOCK_INFO_H);
    }

    /** Orange primary action ({@code Подключиться}). */
    public static Rect dockPrimary() {
        return new Rect(CoopUiTheme.DOCK_PAD, 76f, CoopUiTheme.DOCK_W - CoopUiTheme.DOCK_PAD * 2f, 32f);
    }

    /** Outlined secondary action ({@code Загрузить игру}). */
    public static Rect dockSecondary() {
        return new Rect(CoopUiTheme.DOCK_PAD, 40f, CoopUiTheme.DOCK_W - CoopUiTheme.DOCK_PAD * 2f, 28f);
    }

    /** Ghost action ({@code Настройки}) - text only, no fill. */
    public static Rect dockGhost() {
        return new Rect(CoopUiTheme.DOCK_PAD, 12f, CoopUiTheme.DOCK_W - CoopUiTheme.DOCK_PAD * 2f, 22f);
    }

    // ------------------------------------------------------------------ Host / Join dialog

    /** Centred 720 x 540 card. */
    public static Rect modal(float screenW, float screenH) {
        float x = Math.round((screenW - CoopUiTheme.MODAL_W) * 0.5f);
        float y = Math.round((screenH - CoopUiTheme.MODAL_H) * 0.5f);
        return new Rect(Math.max(0f, x), Math.max(0f, y), CoopUiTheme.MODAL_W, CoopUiTheme.MODAL_H);
    }

    public static float innerW() {
        return INNER_W;
    }

    /** Dialog title; the bold 16 px wordmark in the header. */
    public static Rect modalTitle() {
        return new Rect(PX, CoopUiTheme.MODAL_H - CoopUiTheme.MODAL_PAD_Y - CoopUiTheme.HEADER_H,
                INNER_W - CoopUiTheme.LANG_SEG_W * 2f - CoopUiTheme.CLOSE_W - 24f,
                CoopUiTheme.HEADER_H);
    }

    /** {@code RU} (index 0) and {@code EN} (index 1) segments of the language control. */
    public static Rect modalLang(int index) {
        float closeX = CoopUiTheme.MODAL_W - PX - CoopUiTheme.CLOSE_W;
        float x = closeX - 8f - CoopUiTheme.LANG_SEG_W * (2f - index);
        float y = CoopUiTheme.MODAL_H - CoopUiTheme.MODAL_PAD_Y - CoopUiTheme.HEADER_H;
        return new Rect(x, y, CoopUiTheme.LANG_SEG_W, CoopUiTheme.HEADER_H);
    }

    /** Square close button at the header's right edge. */
    public static Rect modalClose() {
        float x = CoopUiTheme.MODAL_W - PX - CoopUiTheme.CLOSE_W;
        float y = CoopUiTheme.MODAL_H - CoopUiTheme.MODAL_PAD_Y - CoopUiTheme.HEADER_H;
        return new Rect(x, y, CoopUiTheme.CLOSE_W, CoopUiTheme.HEADER_H);
    }

    /** Hairline under the header, spanning the inner width. */
    public static Rect modalDivider() {
        return new Rect(PX, 492f, INNER_W, 1f);
    }

    /** Host (index 0) / Join (index 1) segments; the pair spans the whole inner width. */
    public static Rect modalTab(int index) {
        float w = INNER_W / 2f;
        return new Rect(PX + w * index, 448f, w, CoopUiTheme.TAB_H);
    }

    /** First form row: bottom of its field (the nickname row). */
    public static final float FIRST_ROW_Y = 390f;
    /** Vertical distance between consecutive field bottoms. */
    public static final float ROW_PITCH = 62f;

    /** Bottom edge of form row {@code index}, counted down from the tab strip. */
    public static float rowY(int index) {
        return FIRST_ROW_Y - ROW_PITCH * index;
    }

    /** A full-width (or field+helper) row; {@code helper} reserves a 96 px button on the right. */
    public static Row row(int index, boolean helper) {
        float y = rowY(index);
        float fieldW = helper ? INNER_W - CoopUiTheme.HELP_W - CoopUiTheme.GRID : INNER_W;
        Rect label = new Rect(PX, y + CoopUiTheme.FIELD_H + CoopUiTheme.LABEL_GAP, INNER_W, CoopUiTheme.LABEL_H);
        Rect field = new Rect(PX, y, fieldW, CoopUiTheme.FIELD_H);
        Rect help = helper
                ? new Rect(PX + INNER_W - CoopUiTheme.HELP_W, y, CoopUiTheme.HELP_W, CoopUiTheme.HELPER_H)
                : null;
        return new Row(label, field, help);
    }

    /** Port (left) + password (right) pair; the right column may reserve a helper button. */
    public static Pair pairRow(int index, float leftW, boolean rightHelper) {
        float y = rowY(index);
        float rightX = PX + leftW + CoopUiTheme.GRID;
        float rightW = PX + INNER_W - rightX - (rightHelper ? CoopUiTheme.HELP_W + CoopUiTheme.GRID : 0f);
        Rect labelY = new Rect(PX, y + CoopUiTheme.FIELD_H + CoopUiTheme.LABEL_GAP, INNER_W, CoopUiTheme.LABEL_H);
        Row left = new Row(new Rect(PX, labelY.y(), leftW, CoopUiTheme.LABEL_H),
                new Rect(PX, y, leftW, CoopUiTheme.FIELD_H), null);
        Row right = new Row(new Rect(rightX, labelY.y(), rightW, CoopUiTheme.LABEL_H),
                new Rect(rightX, y, rightW, CoopUiTheme.FIELD_H),
                rightHelper ? new Rect(PX + INNER_W - CoopUiTheme.HELP_W, y, CoopUiTheme.HELP_W, CoopUiTheme.HELPER_H) : null);
        return new Pair(left, right);
    }

    /** Small ghost legend button (Sector size / star age / UPnP). */
    public static Rect legend(int index) {
        float w = 136f;
        float gap = 12f;
        return new Rect(PX + (w + gap) * index, 162f, w, CoopUiTheme.LEGEND_H);
    }

    /** Inset band that holds the two or three status lines, filling the space above the action bar. */
    public static Rect statusBand() {
        return new Rect(PX, 76f, INNER_W, 74f);
    }

    /** One status line inside {@link #statusBand()} ({@code 0..2}, top to bottom). */
    public static Rect statusLine(int index) {
        float top = statusBand().top() - 8f;
        float h = 18f;
        return new Rect(PX + 12f, top - h - (h + 4f) * index, INNER_W - 24f, h);
    }

    /** The single orange primary action, pinned bottom-left. */
    public static Rect actionPrimary() {
        return new Rect(PX, 20f, CoopUiTheme.PRIMARY_W, CoopUiTheme.ACTION_H);
    }

    /** Secondary action next to the destructive one, right-aligned. */
    public static Rect actionSecondary() {
        float dangerX = CoopUiTheme.MODAL_W - PX - CoopUiTheme.DANGER_W;
        return new Rect(dangerX - CoopUiTheme.GRID - CoopUiTheme.SECONDARY_W, 20f,
                CoopUiTheme.SECONDARY_W, CoopUiTheme.ACTION_H);
    }

    /** The only red control on the surface. */
    public static Rect actionDanger() {
        return new Rect(CoopUiTheme.MODAL_W - PX - CoopUiTheme.DANGER_W, 20f,
                CoopUiTheme.DANGER_W, CoopUiTheme.ACTION_H);
    }
}
