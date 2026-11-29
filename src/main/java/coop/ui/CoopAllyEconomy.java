package coop.ui;

import coop.net.CoopMessages;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The partner's campaign economy, as the small panel under the COOP line shows it: supplies on hand
 * and the daily drain, fuel against the tank, and how full the holds are.
 *
 * <p><b>Where the numbers come from.</b> The partner's own engine, not this one: each side sends an
 * {@link CoopMessages.Type#ALLY_ECONOMY} every ~2 s, so the host reads the guest's fleet and the
 * guest reads the host's. Supplies are {@code CargoAPI.getCommodityQuantity("supplies")}, the drain
 * is {@code FleetLogisticsAPI.getTotalSuppliesPerDay()}, the tank is {@code getFuel()/getMaxFuel()},
 * and the holds are {@code getSpaceUsed()/getMaxCapacity()}.
 *
 * <p><b>Why fuel is per light year.</b> Starsector has no "fuel per day": fuel is burned by
 * distance, and the engine's own metric is {@code FleetLogisticsAPI.getFuelCostPerLightYear()}. A
 * per-day figure would be an invention; this one is what the fleet screen itself shows.
 *
 * <p><b>Staleness.</b> The panel is a reading, not a memory: anything older than
 * {@link #STALE_AFTER_MILLIS} — a partner who paused for a dialog, or an outage — prints
 * {@code "нет данных"} rather than a number that stopped being true. The formatter takes the clock
 * as an argument so this rule is testable without a game.
 *
 * <p>Engine-free and GL-free on purpose: every string the panel draws is produced here and asserted
 * in {@code CoopAllyEconomyTest}, and {@link CoopLinkHud} only places the lines.
 *
 * @param partnerName        the other player's name, as the session knows it; blank draws the bare
 *                           heading
 * @param hasData            true once an {@code ALLY_ECONOMY} has been applied for this partner;
 *                           false draws the heading plus "no data" instead of four zeroes
 * @param supplies           supplies in the partner's holds
 * @param suppliesPerDay     {@code getTotalSuppliesPerDay()}, normally negative while a fleet is
 *                           flying; kept signed, because "-12.5/day" is the whole point
 * @param fuel               fuel in the partner's tank
 * @param fuelMax            the partner's tank capacity
 * @param fuelPerLightYear   {@code getFuelCostPerLightYear()}
 * @param cargoUsed          space used in the partner's holds
 * @param cargoMax           total hold capacity
 * @param sampledAtMillis    wall clock of the local reception of the sample; 0 means "never"
 */
public record CoopAllyEconomy(String partnerName,
                              boolean hasData,
                              float supplies,
                              float suppliesPerDay,
                              float fuel,
                              float fuelMax,
                              float fuelPerLightYear,
                              float cargoUsed,
                              float cargoMax,
                              long sampledAtMillis) {

    /**
     * How long a sample stays on screen. Two seconds between sends, so this is two missed messages
     * plus margin: a single dropped frame must not blank the panel, and a partner who stopped
     * sending must not keep a stale reading in front of the player.
     */
    public static final long STALE_AFTER_MILLIS = 5_000L;

    /** The heading word; the partner's name is appended upper-cased. */
    public static final String HEADING_EN = "PARTNER";
    public static final String HEADING_RU = "НАПАРНИК";

    /** What the panel says when it has a partner but no current reading. */
    public static final String NO_DATA_EN = "no data";
    public static final String NO_DATA_RU = "нет данных";

    /** Heading-only record: the partner is known, the economy is not (yet, or any more). */
    public static CoopAllyEconomy pending(String partnerName) {
        return new CoopAllyEconomy(partnerName, false, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0L);
    }

    /** A received sample, stamped with the local clock at the moment it was applied. */
    public static CoopAllyEconomy received(CoopMessages.AllyEconomy body, String partnerName,
                                           long receivedAtMillis) {
        if (body == null) {
            return pending(partnerName);
        }
        return new CoopAllyEconomy(partnerName, true,
                body.supplies(), body.suppliesPerDay(),
                body.fuel(), body.fuelMax(), body.fuelPerLightYear(),
                body.cargoUsed(), body.cargoMax(), receivedAtMillis);
    }

    /**
     * True when there is nothing current to draw: no sample yet, or one older than
     * {@link #STALE_AFTER_MILLIS}. A clock that went backwards (a save reload resets nothing here,
     * but the wall clock can step) also counts as stale rather than as "fresh forever".
     */
    public boolean stale(long nowMillis) {
        return !hasData || sampledAtMillis <= 0L
                || nowMillis - sampledAtMillis > STALE_AFTER_MILLIS
                || nowMillis < sampledAtMillis;
    }

    /** Holds, 0-100, or -1 when there is no capacity to divide by. */
    public int cargoPercent() {
        return cargoMax <= 0f ? -1 : Math.round(Math.max(0f, cargoUsed) / cargoMax * 100f);
    }

    /** The panel in the font-safe default separator. */
    public static List<String> format(CoopAllyEconomy economy, long nowMillis) {
        return format(economy, nowMillis, CoopHudState.SEPARATOR_DOT);
    }

    /**
     * The panel, line by line: heading first, then three readings — or the heading and
     * {@code "нет данных"} when there is nothing current.
     *
     * <p>Empty list when there is no partner at all ({@code economy == null}); the HUD draws no box
     * in that case, which is the difference between "solo" and "waiting for the first sample".
     *
     * <p>Shapes (RU / EN):
     * <pre>
     * НАПАРНИК АРТУР                    PARTNER ARTUR
     * supplies 1 234 · -12.5/сут        supplies 1 234 · -12.5/day
     * fuel 890/2000 · 3.2/св.год        fuel 890/2000 · 3.2/ly
     * cargo 145/300 (48%)               cargo 145/300 (48%)
     *
     * НАПАРНИК АРТУР                    PARTNER ARTUR
     * нет данных                        no data
     * </pre>
     *
     * @param separator {@link CoopHudState#SEPARATOR_DOT} or {@link CoopHudState#SEPARATOR_PIPE};
     *                  null or blank falls back to the pipe, which every bitmap font has
     */
    public static List<String> format(CoopAllyEconomy economy, long nowMillis, String separator) {
        List<String> lines = new ArrayList<>(4);
        if (economy == null) {
            return lines;
        }
        String sep = separator == null || separator.isEmpty()
                ? CoopHudState.SEPARATOR_PIPE
                : separator;
        lines.add(heading(economy.partnerName()));
        if (economy.stale(nowMillis)) {
            lines.add(CoopUiLang.tr(NO_DATA_EN, NO_DATA_RU));
            return lines;
        }
        String perDay = CoopUiLang.tr("day", "сут");
        String perLightYear = CoopUiLang.tr("ly", "св.год");
        StringBuilder supplies = new StringBuilder(32);
        supplies.append("supplies ").append(count(economy.supplies()))
                .append(sep).append(decimal(economy.suppliesPerDay())).append('/').append(perDay);
        lines.add(supplies.toString());

        StringBuilder fuel = new StringBuilder(32);
        fuel.append("fuel ").append(whole(economy.fuel()))
                .append('/').append(whole(economy.fuelMax()))
                .append(sep).append(decimal(economy.fuelPerLightYear()))
                .append('/').append(perLightYear);
        lines.add(fuel.toString());

        StringBuilder cargo = new StringBuilder(32);
        cargo.append("cargo ").append(whole(economy.cargoUsed()));
        int percent = economy.cargoPercent();
        if (percent >= 0) {
            cargo.append('/').append(whole(economy.cargoMax()))
                    .append(" (").append(percent).append("%)");
        }
        lines.add(cargo.toString());
        return lines;
    }

    /** {@code НАПАРНИК АРТУР} / {@code PARTNER ARTUR}; a nameless partner draws the word alone. */
    static String heading(String partnerName) {
        String word = CoopUiLang.tr(HEADING_EN, HEADING_RU);
        String name = partnerName == null ? "" : partnerName.trim();
        if (name.isEmpty()) {
            return word;
        }
        return word + ' ' + name.toUpperCase(Locale.ROOT);
    }

    /**
     * A quantity as the panel shows it: rounded to a whole unit and grouped in threes with a plain
     * ASCII space, which every bitmap font has and which no locale can turn into a different glyph.
     * Supplies and cargo capacity are whole numbers in the game; a fraction of a unit is not worth a
     * fourth character on a glance-only panel.
     */
    static String count(float value) {
        long rounded = Math.round(value);
        return groupThousands(rounded);
    }

    /**
     * A number inside an {@code a/b} pair, ungrouped: the pair reads as one figure ("890/2000"), and
     * a space in the denominator would break the slash reading it was written for.
     */
    static String whole(float value) {
        return Long.toString(Math.round(value));
    }

    /** 1234 → "1 234"; negatives keep the sign in front ("-1 234"). */
    static String groupThousands(long value) {
        boolean negative = value < 0;
        String digits = Long.toString(Math.abs(value));
        StringBuilder out = new StringBuilder(digits.length() + digits.length() / 3 + 1);
        if (negative) {
            out.append('-');
        }
        for (int i = 0; i < digits.length(); i++) {
            if (i > 0 && (digits.length() - i) % 3 == 0) {
                out.append(' ');
            }
            out.append(digits.charAt(i));
        }
        return out.toString();
    }

    /** One decimal, dot form, locale-independent — the wire's own shape for a rate. */
    static String decimal(float value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }
}
