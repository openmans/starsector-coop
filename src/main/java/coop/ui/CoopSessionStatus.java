package coop.ui;

import coop.net.CoopMessages;

/**
 * R4: one frame's worth of <em>session health</em> for the second HUD row — ping, jitter (the
 * "quality" number), datagram loss, the transport, the state-stream rate, the combat tick's dropped
 * message count and how many players are in the session.
 *
 * <p><b>Why a second line at all.</b> {@link CoopHudState#formatLine} answers "who am I, what is the
 * session doing, who holds the pause". That line is already at the edge of what a player reads at a
 * glance, and every number the link grows (jitter, dropped combat messages, party size) makes it
 * longer. This record is the opposite: one short verdict — {@code COOP · 24 ms · 2 ms · ok} — that
 * only grows the segments that are actually wrong. The HUD draws it as its own row, so the role line
 * keeps its wording and this one keeps its brevity.
 *
 * <p><b>Nothing here is measured.</b> Every value is copied from state the pump already owns:
 * {@code CoopLinkQuality} for ping/jitter/loss, the live combat session for the drop counter,
 * {@code CoopSessionState.totalPlayerCount()} for the party. No traffic is generated, no timer runs,
 * and the class itself is engine-free (no {@code Global}, no GL) so the wording is unit-testable.
 *
 * <p><b>Collapse rule.</b> {@link #healthy()} decides between the short form and the expanded one;
 * {@link #format} is the only place that knows which segments belong to which. A segment is drawn
 * only when it says something: no {@code loss 0%}, no {@code udp} (that is the normal transport), no
 * {@code players 2} (that is the standard pair). What is left when everything is fine is exactly the
 * example the roadmap asked for.
 *
 * @param active          true only while a gameplay session is live on both sides; false suppresses
 *                        the whole row (outside a session the numbers are stale readings of a link
 *                        that no longer exists)
 * @param rttMillis       smoothed round-trip time, or null before the first PONG is matched
 * @param jitterMillis    standard deviation of the state stream's inter-arrival spacing; 0 means "no
 *                        measurable jitter", which is also what an estimator with fewer than two
 *                        samples answers — the HUD shows the number it is given rather than guessing
 * @param lossPercent     raw datagram loss over the loss window, 0-100
 * @param tcpFallback     true when the state stream is wrapped in TCP because UDP is being eaten (or
 *                        is impossible on this wire, as on the relay)
 * @param cadenceHz       the state streams' current tier rate; 0 when unknown. Below
 *                        {@link CoopHudState#DEFAULT_CADENCE_HZ} is the degraded floor tier and counts
 *                        as a warning, above it is drawn but not blamed
 * @param droppedMessages messages the live combat session's bounded queues had to drop because the
 *                        tick was not consuming them; 0 outside a combat session
 * @param players         total players in the session, both sides included; the same number on the
 *                        host and on every guest, because the host publishes it
 * @param arenaPilots     R5-2 M3: how many pilots the live-combat arena is holding, from the
 *                        session's client set. Zero outside a live battle and zero on a guest,
 *                        which keeps no roster of its own; the row names it only when more than
 *                        one pilot is flying
 */
public record CoopSessionStatus(boolean active,
                                Integer rttMillis,
                                int jitterMillis,
                                int lossPercent,
                                boolean tcpFallback,
                                int cadenceHz,
                                int droppedMessages,
                                int players,
                                int arenaPilots) {

    /** Leading token of every row; also what makes the line greppable in a screenshot. */
    public static final String BADGE = "COOP";

    /** Everything is fine: the row is short and the verdict is this word. */
    public static final String VERDICT_OK = "ok";
    /** Works, but something is off: TCP fallback, some loss, dropped messages, the floor tier. */
    public static final String VERDICT_WARN = "warn";
    /** One of the doctor's thresholds is met: RTT or loss past the degraded line. */
    public static final String VERDICT_DEGRADED = "degraded";

    /**
     * The shared-pause banner: who is holding the world still and what exactly they are doing.
     *
     * <p>Lives here, next to the other HUD wording, because it has to be formattable in a unit test
     * with no sector and no GL — and because {@code "paused by guest's screen"} was the answer to
     * "the game is frozen" that told a player nothing about which of them did it or why.
     *
     * <p>Shapes (RU / EN):
     * <pre>
     * Пауза · клиент Артур · Al Gebbar · бой с «Пиратский крейсер»     Paused · guest Artur · Al Gebbar · fighting "Pirate Cruiser"
     * Пауза · клиент Артур · станция «Кумовская верфь»                 Paused · guest Artur · station "Kumovskaya Verf"
     * Пауза · клиент Артур · гиперпространство · экран флота           Paused · guest Artur · hyperspace · fleet screen
     * Пауза · клиент Артур · торговля со станцией «X»                  Paused · guest Artur · trade at "X"
     * Пауза · клиент Артур · экран флота                               Paused · guest Artur · fleet screen
     * Пауза · хост · ручная пауза                                      Paused · host · manual pause
     * Пауза · хост                                                     Paused · host
     * </pre>
     *
     * @param authorLabel the already-localized holder ("хост", "клиент Артур"); blank means nobody
     * @param reason      what they are doing; null or {@link CoopMessages.PauseReason#NONE} draws the
     *                    author alone rather than guessing
     * @param target      the named target (enemy fleet, market, core tab id, or {@code MENU}), or
     *                    null/blank when the reason does not name one
     * @param separator   {@link CoopHudState#SEPARATOR_DOT} or {@link CoopHudState#SEPARATOR_PIPE};
     *                    null or blank falls back to the pipe, which every bitmap font has
     * @return the banner, or {@code ""} when nobody holds the pause
     */
    public static String formatPauseBanner(String authorLabel, CoopMessages.PauseReason reason,
                                           String target, String separator) {
        return formatPauseBanner(authorLabel, reason, target, null, separator);
    }

    /**
     * The same banner with R8.5's location segment: {@code Пауза · клиент Артур · Al Gebbar · экран
     * флота}. The place follows the holder and precedes the reason, so the four shapes above read as
     * one sentence.
     *
     * <p>When the place already names the reason's target - a trade pause at
     * {@code Jangala} carries both {@code station:Jangala} and {@code target=Jangala} - the reason
     * phrase is dropped rather than repeated. The station is the answer; "торговля со станцией
     * «Jangala»" after it would be the same words twice.
     *
     * @param place the location read on the holder's side, or null/unknown for none
     */
    public static String formatPauseBanner(String authorLabel, CoopMessages.PauseReason reason,
                                           String target, CoopPausePlace place, String separator) {
        String author = authorLabel == null ? "" : authorLabel.trim();
        CoopMessages.PauseReason why = reason == null ? CoopMessages.PauseReason.NONE : reason;
        if (author.isEmpty() && why == CoopMessages.PauseReason.NONE) {
            return "";
        }
        String sep = separator == null || separator.isEmpty()
                ? CoopHudState.SEPARATOR_PIPE
                : separator;
        String name = target == null ? "" : target.trim();
        StringBuilder line = new StringBuilder(64);
        line.append(CoopUiLang.tr("Paused", "Пауза"));
        if (!author.isEmpty()) {
            line.append(sep).append(author);
        }
        CoopPausePlace where = place == null ? CoopPausePlace.unknown() : place;
        if (where.known()) {
            line.append(sep).append(where.label());
        }
        boolean repeatedByPlace = where.namesSameAs(name)
                && (why == CoopMessages.PauseReason.TRADE || why == CoopMessages.PauseReason.DIALOG);
        String phrase = repeatedByPlace ? "" : pausePhrase(why, name);
        if (!phrase.isEmpty()) {
            line.append(sep).append(phrase);
        }
        return line.toString();
    }

    /**
     * The "what they are doing" half of {@link #formatPauseBanner}. Each reason owns its own grammar:
     * a named entity is quoted («…» / "…"), a core tab is a noun phrase of its own, and an un-named
     * target degrades to the generic wording rather than an empty pair of quotes.
     */
    static String pausePhrase(CoopMessages.PauseReason reason, String target) {
        String name = target == null ? "" : target.trim();
        boolean named = !name.isEmpty();
        return switch (reason == null ? CoopMessages.PauseReason.NONE : reason) {
            case NONE -> "";
            case KEY -> CoopUiLang.tr("manual pause", "ручная пауза");
            case COMBAT -> named
                    ? CoopUiLang.tr("fighting \"" + name + "\"", "бой с «" + name + "»")
                    : CoopUiLang.tr("combat", "бой");
            case DIALOG -> named
                    ? CoopUiLang.tr("dialog with \"" + name + "\"", "диалог с «" + name + "»")
                    : CoopUiLang.tr("dialog", "диалог");
            case TRADE -> named
                    ? CoopUiLang.tr("trade at \"" + name + "\"", "торговля со станцией «" + name + "»")
                    : CoopUiLang.tr("trade", "торговля");
            case SCREEN -> screenPhrase(name, named);
        };
    }

    /**
     * Core tabs (and the in-game menu) as words. The wire carries the {@code CoreUITabId} name, which
     * is engine vocabulary — {@code FLEET}, not "экран флота" — so the translation belongs here, next
     * to the other wording, and an unknown tab lands as a quoted name rather than disappearing.
     */
    private static String screenPhrase(String name, boolean named) {
        if (!named) {
            return CoopUiLang.tr("screen", "экран");
        }
        return switch (name.toUpperCase(java.util.Locale.ROOT)) {
            case "FLEET" -> CoopUiLang.tr("fleet screen", "экран флота");
            case "CHARACTER" -> CoopUiLang.tr("character screen", "экран персонажа");
            case "REFIT" -> CoopUiLang.tr("refit screen", "переоборудование");
            case "CARGO" -> CoopUiLang.tr("cargo hold", "трюм");
            case "INTEL" -> CoopUiLang.tr("intel screen", "интеллект");
            case "MENU" -> CoopUiLang.tr("menu", "меню");
            default -> CoopUiLang.tr("screen \"" + name + "\"", "экран «" + name + "»");
        };
    }

    /**
     * RTT at or above this is degraded. Mirrors {@code CoopLinkQuality.DEGRADED_RTT_MILLIS}, which is
     * package-private in {@code coop.net}; duplicated here for the same reason
     * {@link CoopSessionIntelModel} duplicates it — this file is the engine-free presentation layer
     * and cannot depend on a constant it is not allowed to see.
     */
    public static final int DEGRADED_RTT_MILLIS = 400;
    /** Loss at or above this is degraded. Mirrors {@code CoopLinkQuality.DEGRADED_LOSS_PERCENT}. */
    public static final int DEGRADED_LOSS_PERCENT = 10;

    /**
     * The party size that is not worth a segment. A standard co-op session is two players, so saying
     * "players 2" on every frame of every session would be the noise the collapse rule exists to
     * avoid; three or four is news, and so is a host sitting on an empty table.
     */
    public static final int DEFAULT_PLAYERS = 2;

    /**
     * The arena size that is not worth a segment: a 1:1 battle has one pilot, which is what the row
     * always implied. Three-player sessions get {@code pilots 2} or {@code pilots 3}.
     */
    public static final int DEFAULT_ARENA_PILOTS = 1;

    /** Pre-R5-2-M3 shape: no arena roster, which is also what every non-combat frame reports. */
    public CoopSessionStatus(boolean active, Integer rttMillis, int jitterMillis, int lossPercent,
                             boolean tcpFallback, int cadenceHz, int droppedMessages, int players) {
        this(active, rttMillis, jitterMillis, lossPercent, tcpFallback, cadenceHz,
                droppedMessages, players, 0);
    }

    public CoopSessionStatus {
        jitterMillis = Math.max(0, jitterMillis);
        lossPercent = Math.max(0, Math.min(100, lossPercent));
        cadenceHz = Math.max(0, cadenceHz);
        droppedMessages = Math.max(0, droppedMessages);
        players = Math.max(0, players);
        arenaPilots = Math.max(0, arenaPilots);
    }

    /** No session: the row is not drawn at all. */
    public static CoopSessionStatus inactive() {
        return new CoopSessionStatus(false, null, 0, 0, false, 0, 0, 0, 0);
    }

    /** RTT or loss past the doctor's thresholds; this is the verdict the intel page also paints. */
    public boolean degraded() {
        boolean slow = rttMillis != null && rttMillis >= DEGRADED_RTT_MILLIS;
        return slow || lossPercent >= DEGRADED_LOSS_PERCENT;
    }

    /**
     * True when something is off but not past a degraded threshold: the TCP fallback, any loss short
     * of the threshold, dropped combat messages, or the state streams sitting at the floor tier.
     *
     * <p>Deliberately not folded into {@link #degraded()}: "your link is lossy" and "your link is on
     * TCP" are different sentences in the feed and stay different here.
     */
    public boolean warn() {
        if (degraded()) {
            return false;
        }
        boolean floorTier = cadenceHz > 0 && cadenceHz < CoopHudState.DEFAULT_CADENCE_HZ;
        return tcpFallback || lossPercent > 0 || droppedMessages > 0 || floorTier;
    }

    /** {@link #VERDICT_OK}, {@link #VERDICT_WARN} or {@link #VERDICT_DEGRADED}; the row's last word. */
    public String verdict() {
        if (degraded()) {
            return VERDICT_DEGRADED;
        }
        return warn() ? VERDICT_WARN : VERDICT_OK;
    }

    /**
     * True when the row may collapse to its short form. False for an inactive status: no session is
     * not a healthy session, and a caller that asks this before checking {@link #active()} gets the
     * cautious answer rather than the convenient one.
     */
    public boolean healthy() {
        return active && VERDICT_OK.equals(verdict());
    }

    /** The row in the font-safe default separator; see {@link #format(CoopSessionStatus, String)}. */
    public static String format(CoopSessionStatus status) {
        return format(status, CoopHudState.SEPARATOR_DOT);
    }

    /**
     * Renders the row. Empty when there is no session — the caller draws nothing rather than a row
     * of zeroes that would read as a dead link.
     *
     * <p>Shapes:
     * <pre>
     * healthy   COOP · 24 ms · 2 ms · ok
     * warning   COOP · 24 ms · 9 ms · loss 4% · tcp fallback · drop 12 · 5 Hz · players 3 · pilots 2 · warn
     * degraded  COOP · 512 ms · 40 ms · loss 22% · degraded
     * </pre>
     *
     * @param separator {@link CoopHudState#SEPARATOR_DOT} or {@link CoopHudState#SEPARATOR_PIPE};
     *                  null or blank falls back to the pipe, which every bitmap font has
     */
    public static String format(CoopSessionStatus status, String separator) {
        if (status == null || !status.active()) {
            return "";
        }
        String sep = separator == null || separator.isEmpty()
                ? CoopHudState.SEPARATOR_PIPE
                : separator;
        StringBuilder line = new StringBuilder(72);
        line.append(BADGE).append(sep);
        // "ping --" rather than a bare "--": the second number on this line is also a duration, and
        // two unlabelled dashes would leave the reader unable to tell which one is missing.
        line.append(status.rttMillis() == null ? "ping --" : status.rttMillis() + " ms");
        line.append(sep).append(status.jitterMillis()).append(" ms");
        if (status.lossPercent() > 0) {
            line.append(sep).append("loss ").append(status.lossPercent()).append('%');
        }
        if (status.tcpFallback()) {
            line.append(sep).append("tcp fallback");
        }
        if (status.droppedMessages() > 0) {
            line.append(sep).append("drop ").append(status.droppedMessages());
        }
        if (status.cadenceHz() > 0 && status.cadenceHz() != CoopHudState.DEFAULT_CADENCE_HZ) {
            line.append(sep).append(status.cadenceHz()).append(" Hz");
        }
        if (status.players() != DEFAULT_PLAYERS) {
            line.append(sep).append("players ").append(status.players());
        }
        // R5-2 M3: only worth saying when more than one pilot is in the arena — a 1:1 fight's
        // single pilot is the ordinary case the row already implies.
        if (status.arenaPilots() > DEFAULT_ARENA_PILOTS) {
            line.append(sep).append("pilots ").append(status.arenaPilots());
        }
        line.append(sep).append(status.verdict());
        return line.toString();
    }
}
