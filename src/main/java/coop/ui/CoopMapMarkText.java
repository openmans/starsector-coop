package coop.ui;

import java.util.Locale;

/**
 * R8.1: the words a marked spot turns into — one feed line for the intel log, one row for the HUD,
 * and the distance each of them carries.
 *
 * <p><b>Two surfaces, one fact.</b> The feed line is the record of what happened and names every
 * field; the HUD row is the thing a player looks at while flying and holds the arrow, the name and
 * the distance. Both are built from the same {@link CoopMapMark.View}, so the two can never disagree
 * about where the mark is.
 *
 * <p><b>The arrow is ASCII on purpose.</b> The campaign HUD's bitmap font carries 300 glyphs and no
 * arrows (checked: {@code insignia15LTaa.fnt} has no U+2190..U+2195), so an arrow drawn as
 * {@code ->}, {@code ^}, {@code <v} is what actually renders. A missing glyph in the middle of the
 * line would read as a bug, and the separator itself already falls back from {@code ·} to {@code |}
 * for the same reason (see {@link CoopHudState#SEPARATOR_PIPE}).
 *
 * <p><b>Numbers.</b> Distances are grouped with spaces - {@code 1 240 su} - in both languages:
 * it is how a Russian reader groups digits, and the English player reads the same string as plain
 * thousands. {@code su} is the engine's own unit and is not translated (the fleet screen uses it).
 *
 * Also home of {@link #distanceSu}, which {@link CoopPartnerWhere} uses for the R8.2 row: one number
 * spelled one way across both features.
 */
public final class CoopMapMarkText {

    private CoopMapMarkText() {
    }

    /**
     * The feed line the receiver gets, and the one the sender gets about their own press.
     *
     * <p>{@code Артур отметил: Derinkuyu — Al Gebbar, 1 240 su}
     *
     * @param view  this side's view of the mark
     * @return the line, or {@code ""} for null input
     */
    public static String feedLine(CoopMapMark.View view) {
        if (view == null) {
            return "";
        }
        String sender = view.senderName().isEmpty()
                ? CoopUiLang.tr("Partner", "Напарник") : view.senderName();
        return CoopUiLang.tr(
                sender + " marked: " + view.displayLabel(),
                sender + " отметил: " + view.displayLabel())
                + placeSuffix(view);
    }

    /**
     * What the presser reads about their own mark. Same shape as {@link #feedLine}, first person,
     * and its only job is to confirm the press did something before the partner's copy arrives.
     */
    public static String ownFeedLine(String label, String systemName) {
        String name = label == null || label.isBlank()
                ? CoopUiLang.tr(CoopMapMark.UNNAMED_LABEL_EN, CoopMapMark.UNNAMED_LABEL_RU)
                : label.trim();
        String system = systemName == null ? "" : systemName.trim();
        return CoopUiLang.tr("You marked: " + name, "Вы отметили: " + name)
                + (system.isEmpty() ? "" : " — " + system);
    }

    /**
     * The HUD row: arrow, name, who marked it, distance.
     *
     * <p>{@code -> Derinkuyu · Артур · 1 240 su}
     *
     * <p>A mark in another system has no arrow to show - it is not on the map being flown - so the
     * row keeps the name and says which system and that it is elsewhere.
     *
     * @param separator the HUD's middle-dot-or-pipe choice; null uses the middle dot
     * @return the row, or {@code ""} for null input
     */
    public static String hudLine(CoopMapMark.View view, String separator) {
        if (view == null) {
            return "";
        }
        String sep = separator == null ? CoopHudState.SEPARATOR_DOT : separator;
        StringBuilder out = new StringBuilder();
        if (view.hasBearing()) {
            String arrow = arrow(view.bearingDegrees());
            if (!arrow.isEmpty()) {
                out.append(arrow).append(' ');
            }
        }
        out.append(view.displayLabel());
        if (!view.senderName().isEmpty()) {
            out.append(sep).append(view.senderName());
        }
        if (view.sameSystem() && view.hyperspace()) {
            out.append(sep).append(CoopUiLang.tr("hyperspace", "гиперпространство"));
            return out.toString();
        }
        String system = view.systemName().isEmpty()
                ? CoopUiLang.tr("unknown system", "неизвестная система")
                : view.systemName();
        if (view.hasBearing()) {
            out.append(sep).append(system).append(sep).append(distanceSu(view.distanceSu()));
            return out.toString();
        }
        if (!system.isEmpty()) {
            out.append(sep).append(system);
        }
        out.append(sep).append(CoopUiLang.tr("other system", "другая система"));
        return out.toString();
    }

    /**
     * What follows the action in {@link #feedLine}: the place and the distance, or the honest
     * alternative when there is no shared map to measure across.
     */
    private static String placeSuffix(CoopMapMark.View view) {
        if (view.sameSystem() && view.hyperspace()) {
            return " — " + CoopUiLang.tr("hyperspace", "гиперпространство");
        }
        String system = view.systemName().isEmpty()
                ? CoopUiLang.tr("unknown system", "неизвестная система")
                : view.systemName();
        if (view.hasBearing()) {
            return " — " + system + ", " + distanceSu(view.distanceSu());
        }
        return " — " + system + ", " + CoopUiLang.tr("other system", "другая система");
    }

    /**
     * One distance, grouped in threes with spaces: {@code 1 240 su}. Rounded to whole su because a
     * mark is not a navigation solution - the campaign map's own numbers are whole units too.
     */
    public static String distanceSu(float su) {
        long value = Math.round(Math.max(0f, su));
        String digits = Long.toString(value);
        StringBuilder out = new StringBuilder(digits.length() + 3);
        for (int i = 0; i < digits.length(); i++) {
            int remaining = digits.length() - i;
            out.append(digits.charAt(i));
            if (remaining > 1 && (remaining - 1) % 3 == 0) {
                out.append(' ');
            }
        }
        return out + " su";
    }

    /**
     * An eight-point compass arrow in ASCII, from a bearing in degrees where 0 is north (up on the
     * campaign map) and the angle grows clockwise. Answers {@code ""} for an unknown bearing.
     */
    public static String arrow(float bearingDegrees) {
        if (bearingDegrees < 0f || Float.isNaN(bearingDegrees)) {
            return "";
        }
        int sector = (int) Math.round(((bearingDegrees % 360f) + 360f) % 360f / 45.0);
        return switch (sector % 8) {
            case 0 -> "^";
            case 1 -> "^>";
            case 2 -> "->";
            case 3 -> "v>";
            case 4 -> "v";
            case 5 -> "<v";
            case 6 -> "<-";
            default -> "<^";
        };
    }

    /** The shortest debug shape of a view, for a log line. Never translated, never shown in-game. */
    public static String describe(CoopMapMark.View view) {
        if (view == null) {
            return "none";
        }
        return String.format(Locale.ROOT, "%s/%s/%s/%.0fsu/%s",
                view.senderName(), view.displayLabel(),
                view.sameSystem() ? "here" : "elsewhere",
                view.distanceSu(), view.label().isEmpty() ? "unlabelled" : "labelled");
    }
}
