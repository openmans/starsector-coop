package coop.ui;

import java.awt.Color;

/**
 * Design tokens shared by the in-game co-op surfaces (title screen {@code CO-OP} card and the
 * Host / Join window), so the two screens cannot drift apart.
 *
 * <p>Deliberately the same palette as the desktop launcher ({@code coop.launcher.CoopTheme}):
 * one dark-space card, one hairline border, one orange accent for the single primary action and
 * nothing else coloured. Green survives only as the meaning of "online" (the status dot), red only
 * for the destructive {@code Disable} action.
 */
public final class CoopUiTheme {

    /** Card fill: the launcher's {@code CARD} #112233. */
    public static final Color CARD = new Color(0x11, 0x22, 0x33);
    /** Hairline card border / dividers: launcher {@code CARD_BORDER} #245169. */
    public static final Color CARD_EDGE = new Color(0x24, 0x51, 0x69);
    /** Text field fill: launcher {@code FIELD} #09131d. */
    public static final Color FIELD = new Color(0x09, 0x13, 0x1d);
    /** Primary text: launcher {@code TEXT} #e6f6ff. */
    public static final Color TEXT = new Color(0xe6, 0xf6, 0xff);
    /** Labels, hints, inactive segment text: launcher {@code MUTED} #8fb5cc. */
    public static final Color MUTED = new Color(0x8f, 0xb5, 0xcc);
    /** The single accent, used for the primary action and the active tab only: #ff9e2c. */
    public static final Color ACCENT = new Color(0xff, 0x9e, 0x2c);
    /** Text drawn on an accent fill (near-black, so the orange stays legible). */
    public static final Color ON_ACCENT = new Color(0x16, 0x10, 0x02);
    /** Status dot "online". */
    public static final Color ONLINE = new Color(0x5b, 0xe0, 0x8a);
    /** Destructive action, and the only red on either surface. */
    public static final Color DANGER = new Color(0xe0, 0x5b, 0x4e);
    public static final Color ON_DANGER = new Color(0xff, 0xe3, 0xdd);

    /** Card fill opacity on the title screen: the starfield must stay faintly visible. */
    public static final float CARD_ALPHA = 0.88f;
    /** Modal card opacity: the game behind it is almost, but not quite, gone. */
    public static final float MODAL_ALPHA = 0.96f;
    /** Full-screen dim behind the modal card. */
    public static final float DIM_ALPHA = 0.82f;

    public static final float DOCK_RADIUS = 6f;
    public static final float MODAL_RADIUS = 8f;
    public static final float HAIRLINE = 1f;

    // ---- Title screen card: 320 x 180, pinned bottom-left with a 24 px margin ----
    public static final float DOCK_W = 320f;
    public static final float DOCK_H = 180f;
    public static final float DOCK_MARGIN = 24f;
    public static final float DOCK_PAD = 12f;
    public static final float DOCK_HEADER_H = 18f;
    public static final float DOCK_INFO_H = 15f;
    /** Tallest a bottom-left card may be without climbing into the centred tutorial box. */
    public static final float DOCK_MAX_H = 184f;

    // ---- Host / Join dialog: 720 x 540, centred ----
    public static final float MODAL_W = 720f;
    public static final float MODAL_H = 540f;
    public static final float MODAL_PAD_X = 20f;
    public static final float MODAL_PAD_Y = 16f;
    /** The layout grid every inset and gap is a multiple of. */
    public static final float GRID = 8f;

    public static final float HEADER_H = 24f;
    public static final float TAB_H = 36f;
    public static final float FIELD_H = 30f;
    public static final float LABEL_H = 14f;
    public static final float LABEL_GAP = 6f;
    public static final float HELP_W = 96f;
    public static final float HELPER_H = 30f;
    public static final float LEGEND_H = 26f;
    public static final float ACTION_H = 44f;
    public static final float PRIMARY_W = 220f;
    public static final float SECONDARY_W = 200f;
    public static final float DANGER_W = 148f;
    public static final float CLOSE_W = 34f;
    public static final float LANG_SEG_W = 36f;

    private CoopUiTheme() {
    }
}
