package coop.combat;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.util.Misc;
import coop.combat.CoopAllyReinforceCoordinator.JoinChoice;
import coop.combat.CoopAllyReinforceCoordinator.JoinOffer;
import coop.combat.CoopAllyReinforceCoordinator.JoinOutcome;
import coop.combat.CoopAllyReinforceCoordinator.JoinReply;
import coop.combat.CoopAllyReinforceCoordinator.JoinResult;
import coop.fleet.CoopMirrorTags;
import coop.util.CoopLog;

import java.util.function.LongSupplier;

/**
 * R13: the thin engine half of {@link CoopBattleJoinPrompt}.
 *
 * <p><b>What it adds to the mod, and what it deliberately does not.</b> No new message type and no
 * new protocol: the invitation is still {@code ALLY_JOIN_OFFER}, the answer is still
 * {@code ALLY_JOIN_REPLY}, the verdict is still {@code ALLY_JOIN_RESULT}, and an in-arena
 * reinforcement is still {@code COMBAT_REINFORCE}. This class only keeps the banner honest between
 * those frames: it looks at the sector once per campaign frame, decides whether the prompt is still
 * about a live battle at a usable distance, and turns a click into the message the existing handlers
 * already parse.
 *
 * <p><b>How "the partner is fighting in my system" is observed.</b> The partner's mirror fleet is
 * this machine's copy of their fleet, so a mirror that reports {@link BattleAPI} is the partner's
 * battle as this side can see it. That observation is the <em>only</em> authority on the end of the
 * battle: a banner that was never backed by an observed battle (raised from an
 * {@code ALLY_JOIN_OFFER} that arrived while the replica was not in this system yet) is instead
 * retired after {@link #UNOBSERVED_BATTLE_END_MILLIS}, because there is nothing else to watch.
 *
 * <p><b>Stuck is not a state.</b> Every path out of {@code JOINING} ends in a verdict or in the
 * model's 8 s watchdog; a click the transport refuses reverts the prompt in the same call instead of
 * leaving the player on "вступаю…". Feed lines for the verdicts themselves are posted by the pump's
 * existing {@code ALLY_JOIN_RESULT} handler — this class speaks only about the two transitions that
 * handler cannot see (the watchdog and the range gate), so a player never reads the same outcome
 * twice.
 */
public final class CoopBattleJoinPromptBridge {

    /**
     * How long a banner may outlive an observed battle before it closes. Three campaign frames at
     * 60 Hz would flicker on a system transition, so the grace is a second and a half: long enough
     * for the replica to come back, short enough that "the fight is over" is not stale news.
     */
    public static final long BATTLE_GONE_GRACE_MILLIS = 1_500L;

    /**
     * Retirement age for a banner that was never backed by an observed battle (the offer-only path).
     * Ten minutes is longer than any campaign battle this mod has to survive; the real close for
     * that case is the {@code NO_BATTLE} verdict.
     */
    public static final long UNOBSERVED_BATTLE_END_MILLIS = 10 * 60_000L;

    /**
     * The wire seam. One implementation lives in {@code CoopNetPump}; tests implement it directly,
     * which is what lets the whole prompt be driven without a transport.
     */
    public interface Channel {
        /** Sends {@code ALLY_JOIN_REPLY}; {@code false} means the frame never left this machine. */
        boolean sendJoinReply(JoinReply reply);

        /** One line in the player's co-op feed. */
        default void postFeed(String line, boolean important) {
        }
    }

    /** Player id → the name to draw. The pump answers from the session roster. */
    public interface PartnerNames {
        String nameOf(String playerId);

        PartnerNames RAW = playerId -> playerId == null ? "" : playerId;
    }

    /** What the frame scan saw: the partner's battle in this system, if there is one. */
    public record PartnerBattle(String playerId, String playerName, String battleKey,
                                String placeName, float distanceSu, Object battle) {
    }

    private final CoopBattleJoinPrompt prompt = new CoopBattleJoinPrompt();
    private final LongSupplier clock;
    private final Channel channel;
    private final PartnerNames names;

    /** The battle object the banner is about, as this side observed it; {@code null} = never seen. */
    private Object observedBattle;
    /** When the observed battle was last in the location scan. */
    private long battleLastSeenAtMillis;
    /** When the banner was raised, for the offer-only retirement rule. */
    private long promptRaisedAtMillis;
    /** The location the last frame scan ran in, so a jump can be noticed without a listener. */
    private String lastLocationKey = "";
    /** Whose battle the banner is about, so the reply can be addressed to them on a multi-guest host. */
    private String partnerPlayerId = "";
    /**
     * R13 (0.6.6): the standing banner was raised from {@code BATTLE_BEGIN} rather than from a local
     * scan, i.e. the fight is in a system this client is not in. Such a banner has no mirror to
     * watch, so only the wire can retire it — see {@link #onPartnerBattleEnded()}.
     */
    private boolean raisedFromWire;
    /**
     * True when the last wire sync put this player in the announced battle's system. Used to speak
     * the arrival edge once: entering the fight's system is the moment the 0.6.6 banner stopped
     * being a "another part of the map" notice and became (or named why it is not yet) a join.
     */
    private boolean wireBattleInLocalSystem;

    public CoopBattleJoinPromptBridge(LongSupplier clock, Channel channel, PartnerNames names) {
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.channel = channel == null ? new Channel() {
            @Override
            public boolean sendJoinReply(JoinReply reply) {
                return false;
            }
        } : channel;
        this.names = names == null ? PartnerNames.RAW : names;
    }

    public CoopBattleJoinPrompt prompt() {
        return prompt;
    }

    /**
     * The HUD text, or {@code ""} when there is no banner. Empty means "draw nothing".
     *
     * <p>Includes the action label — {@code Бой · Артур · Corvus [Вступить]} — because the pill is
     * one line: the roadmap's shape has the label inside it, and a HUD that drew the label
     * separately from the rect the click tests would drift the moment the text changed.
     */
    public String bannerText() {
        CoopBattleJoinPrompt.Banner banner = prompt.activeBanner();
        if (banner == null) {
            return "";
        }
        return banner.actionLabel().isEmpty()
                ? banner.text() : banner.text() + " " + banner.actionLabel();
    }

    /** The whole banner record for a HUD that wants the label and the reason too; {@code null} = none. */
    public CoopBattleJoinPrompt.Banner banner() {
        return prompt.activeBanner();
    }

    public String actionId() {
        return prompt.actionId();
    }

    public boolean actionEnabled() {
        return prompt.actionAvailable();
    }

    public boolean isActive() {
        return !prompt.isIdle();
    }

    /** Whose battle the banner is about, or {@code ""}. The pump addresses the reply with it. */
    public String partnerPlayerId() {
        return partnerPlayerId;
    }

    // ---- frame ---------------------------------------------------------------------------------

    /**
     * One campaign frame: the two model clocks, then the world scan that keeps the banner true.
     *
     * <p>Called from the pump's existing ally-reinforce tick, so it costs one location walk per frame
     * and adds no new timer of its own.
     *
     * @return true when the prompt changed on this frame
     */
    public boolean tick(long nowMillis) {
        boolean changed = prompt.tick(nowMillis);
        if (changed && prompt.state() == CoopBattleJoinPrompt.State.UNAVAILABLE) {
            speakNow("Кооп: " + prompt.reason() + " — вы вернулись в кампанию. Бой ещё идёт.",
                    true);
        } else if (changed && prompt.state() == CoopBattleJoinPrompt.State.DECLINED) {
            // The offer lapsed. The banner stays; say it once so "nothing happened" is explained.
            CoopLog.info(CoopBattleJoinPromptBridge.class,
                    "Coop battle join offer lapsed after " + CoopBattleJoinPrompt.OFFER_TIMEOUT_MILLIS
                            + " ms; the banner stays until the battle ends");
        }

        World world;
        try {
            world = readWorld();
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleJoinPromptBridge.class, "Coop battle join scan failed", ex);
            return changed;
        }
        if (world == null) {
            return changed;
        }
        boolean locationChanged = !world.locationKey().isEmpty()
                && !world.locationKey().equals(lastLocationKey);
        if (locationChanged) {
            lastLocationKey = world.locationKey();
            // R13: a jump is the moment the banner stops being about anything. Nothing observed here
            // can still be "in my system", so the next scan re-decides from scratch.
            if (isActive() && observedBattle == null) {
                CoopLog.info(CoopBattleJoinPromptBridge.class,
                        "Coop entered " + world.locationKey() + "; re-checking the partner battle prompt");
            }
        }

        if (world.playerInBattle()) {
            // This player is fighting their own battle: there is nothing to join, and a banner about
            // somebody else's fight would be one more decision on a screen that already has one.
            if (isActive()) {
                prompt.onBattleEnded();
                observedBattle = null;
                return true;
            }
            return changed;
        }

        PartnerBattle partner = world.partnerBattle();
        if (partner != null) {
            battleLastSeenAtMillis = nowMillis;
            observedBattle = partner.battle();
            partnerPlayerId = partner.playerId();
            if (prompt.isIdle() || !prompt.aboutBattle(partner.battleKey())) {
                if (prompt.offer(partner.battleKey(), "", partner.playerName(), partner.placeName(),
                        nowMillis)) {
                    promptRaisedAtMillis = nowMillis;
                    speakNow("Кооп: " + partner.playerName() + " воюет в " + partner.placeName()
                            + ". Можно вступить (флагман / весь флот) или смотреть.", true);
                    changed = true;
                }
            }
            int rangeSu = CoopAllyReinforceCoordinator.configuredJoinRangeSu();
            boolean inRange = CoopAllyReinforceCoordinator.isWithinJoinRange(
                    partner.distanceSu(), rangeSu);
            if (prompt.availableInRange(inRange)) {
                changed = true;
                speakNow(inRange
                                ? "Кооп: бой рядом — можно вступить."
                                : "Кооп: до боя далеко (" + Math.round(partner.distanceSu())
                                        + " su, предел " + rangeSu + " su) — подлети ближе.",
                        !inRange);
            }
            return changed;
        }

        // No partner battle in this system any more.
        if (!isActive()) {
            observedBattle = null;
            return changed;
        }
        long since = observedBattle != null || battleLastSeenAtMillis > 0L
                ? battleLastSeenAtMillis : promptRaisedAtMillis;
        long grace = observedBattle != null ? BATTLE_GONE_GRACE_MILLIS : UNOBSERVED_BATTLE_END_MILLIS;
        if (since > 0L && nowMillis - since >= grace) {
            String was = prompt.partnerName();
            if (prompt.onBattleEnded()) {
                observedBattle = null;
                battleLastSeenAtMillis = 0L;
                speakNow(was.isEmpty() ? "Кооп: бой закончился."
                        : "Кооп: бой " + was + " закончился — предложение вступить снято.", false);
                return true;
            }
        }
        return changed;
    }

    /**
     * An inbound {@code ALLY_JOIN_OFFER} — the same frame the dialog is built from. The prompt is
     * raised here so a player who closes or misses the dialog still has the choice on the HUD, with
     * the offer id kept for the retry.
     *
     * @return true when a banner was raised
     */
    public boolean onOffer(JoinOffer offer, long nowMillis) {
        if (offer == null) {
            return false;
        }
        String place = localLocationName();
        String key = battleKey(offer.fighterPlayerId(), place);
        boolean raised = prompt.offer(key, offer.offerId(), offer.fighterName(), place, nowMillis);
        if (raised) {
            promptRaisedAtMillis = nowMillis;
            partnerPlayerId = offer.fighterPlayerId();
            int rangeSu = CoopAllyReinforceCoordinator.configuredJoinRangeSu();
            boolean inRange = CoopAllyReinforceCoordinator.isWithinJoinRange(
                    offer.distanceSu(), rangeSu);
            prompt.availableInRange(inRange);
            // R13 (0.6.6): an invitation the player cannot take must say so. Until now the banner
            // quietly became "[Подлети ближе]" and the feed said nothing at all, which reads exactly
            // like a broken join button. One line per invitation: this block runs on the raise edge.
            if (!inRange) {
                speakNow(rangeReasonLine(offer.fighterName(), place, offer.distanceSu()), true);
            }
        }
        return raised;
    }

    /**
     * R13 (0.6.6): the partner's battle as the wire reports it — the only view available when the
     * fight is in a system this client is not in.
     *
     * <p><b>Why this exists.</b> The scan reads the partner's <em>mirror</em>, which only exists in a
     * location this client shares, and the fighting side only builds an {@code ALLY_JOIN_OFFER} for a
     * mirror it can see inside {@code coop.allyJoinRange}. A partner who engages half a galaxy away
     * was therefore invisible to both: no banner, no window, and not one line in the feed — the
     * player was left clicking stations that had nothing to do with it. {@code BATTLE_BEGIN} already
     * carries the place name, so the banner can be raised from the frame that announces the fight,
     * and its reason can be spoken.
     *
     * <p><b>The distance is honestly unknown.</b> This client cannot measure a fleet in another
     * system, so the range gate gets {@link Float#NaN} — "not here" — which the prompt already reads
     * as out of range and refuses with {@link CoopBattleJoinPrompt#REASON_OUT_OF_RANGE}. That is the
     * same answer the scan gives a partner who is in this system but too far, and it is the truthful
     * one: the player is told where the fight is and what he would have to do.
     *
     * <p><b>The scan keeps precedence.</b> A battle this client can see is described by the scan,
     * which knows the real distance, so a wire frame for the same fight must not downgrade a joinable
     * banner to "подлети ближе". Only a fight nothing local observes is raised here.
     *
     * @param distanceSu the distance the caller can prove, or {@link Float#NaN} when it cannot
     * @return true when the banner changed because of this call
     */
    public boolean onPartnerBattleStarted(String partnerPlayerId, String partnerName,
                                          String placeName, float distanceSu, long nowMillis) {
        return onPartnerBattleStarted(partnerPlayerId, partnerName, placeName,
                CoopBattleJoinArrival.fromDistance(distanceSu,
                        CoopAllyReinforceCoordinator.configuredJoinRangeSu()),
                nowMillis);
    }

    /**
     * The 0.7.0-exp.6 live fix: the wire-announced battle with the arrival decision. Same wire
     * frame as the 0.6.6 entry point — only the distance/place reading is now computed by
     * {@link CoopBattleJoinArrival} against the player's actual location, so jumping into the
     * partner's system turns the far banner into a usable join (or names the real distance when the
     * fight is still too far away) and speaks + logs the arrival once.
     */
    public boolean onPartnerBattleStarted(String partnerPlayerId, String partnerName,
                                          String placeName,
                                          CoopBattleJoinArrival.Decision reach, long nowMillis) {
        String partner = partnerPlayerId == null ? "" : partnerPlayerId.trim();
        if (partner.isEmpty()) {
            return false;
        }
        if (observedBattle != null && nowMillis - battleLastSeenAtMillis <= BATTLE_GONE_GRACE_MILLIS) {
            // The scan has this fight in view: it is the better witness and has already spoken.
            return false;
        }
        String key = battleKey(partner, placeName);
        // One banner per fight, raised once: the wire repeats this frame at campaign rate, and an
        // offer that re-ran every frame would speak its reason sixty times a second.
        boolean raised = !prompt.aboutBattle(key)
                && prompt.offer(key, "", partnerName, placeName, nowMillis);
        if (!prompt.aboutBattle(key)) {
            // Nothing on screen this fight could speak about.
            return false;
        }
        this.partnerPlayerId = partner;
        boolean inRange = reach != null && reach.joinable();
        boolean nowInLocalSystem = reach != null && reach.sameSystem();
        boolean arrived = !raised && nowInLocalSystem && !wireBattleInLocalSystem;
        boolean rangeChanged = prompt.availableInRange(inRange);
        raisedFromWire = true;
        wireBattleInLocalSystem = nowInLocalSystem;
        if (raised) {
            promptRaisedAtMillis = nowMillis;
        }
        if (!raised && !arrived && !rangeChanged) {
            // The wire repeats this frame at campaign rate; the banner is already right.
            return false;
        }
        if (raised || arrived) {
            speakNow(inRange
                            ? "Кооп: " + partnerLabel(partnerName) + " воюет в " + placeLabel(placeName)
                                    + ". Можно вступить (флагман / весь флот) или смотреть."
                            : rangeReasonLine(partnerName, placeName, reach),
                    true);
        } else {
            speakNow(inRange
                            ? "Кооп: бой рядом — можно вступить."
                            : rangeReasonLine(partnerName, placeName, reach),
                    !inRange);
        }
        CoopLog.info(CoopBattleJoinPromptBridge.class, "Coop battle join: partner=" + partner
                + " place=\"" + placeLabel(placeName) + "\""
                + " sameSystem=" + nowInLocalSystem
                + " distanceSu=" + (reach != null && reach.distanceKnown()
                        ? String.valueOf(Math.round(reach.distanceSu())) : "unknown")
                + " joinable=" + inRange
                + " raised=" + raised
                + " arrived=" + arrived
                + " rangeChanged=" + rangeChanged
                + " state=" + prompt.state());
        return true;
    }

    /**
     * R13 (0.6.6): the partner's battle is over, as the wire reports it.
     *
     * <p>Only retires a banner this client raised <em>from the wire</em>: a banner backed by an
     * observed mirror is retired by the scan, which is what keeps "the fight is over" true to what
     * this side can actually see. Without this a fight in another system would leave its banner up
     * for {@link #UNOBSERVED_BATTLE_END_MILLIS}.
     *
     * @return true when the banner was retired
     */
    public boolean onPartnerBattleEnded() {
        if (!raisedFromWire) {
            return false;
        }
        String was = prompt.partnerName();
        boolean changed = prompt.onBattleEnded();
        raisedFromWire = false;
        wireBattleInLocalSystem = false;
        partnerPlayerId = "";
        if (changed) {
            speakNow(was.isEmpty() ? "Кооп: бой закончился."
                    : "Кооп: бой " + was + " закончился — предложение вступить снято.", false);
        }
        return changed;
    }

    /**
     * The one sentence that answers "why can I not press it": where the fight is and what the player
     * would have to do. {@link Float#NaN} is the wire's "another part of the map", never a distance.
     */
    private String rangeReasonLine(String partnerName, String placeName, float distanceSu) {
        StringBuilder line = new StringBuilder("Кооп: ").append(partnerLabel(partnerName));
        String place = placeLabel(placeName);
        if (!place.isEmpty()) {
            line.append(" воюет в ").append(place);
        }
        if (Float.isNaN(distanceSu) || distanceSu < 0f) {
            line.append(" — бой в другом участке карты, подлети ближе.");
        } else {
            line.append(" — до боя далеко (").append(Math.round(distanceSu)).append(" su, предел ")
                    .append(CoopAllyReinforceCoordinator.configuredJoinRangeSu())
                    .append(" su), подлети ближе.");
        }
        return line.toString();
    }

    /**
     * The same sentence against the arrival decision: unknown distance means the fight is in
     * another system (or its system is unknown), a known distance means the player is in the
     * fight's system but farther than {@code coop.allyJoinRange}.
     */
    private String rangeReasonLine(String partnerName, String placeName,
                                   CoopBattleJoinArrival.Decision reach) {
        if (reach == null || !reach.distanceKnown()) {
            return rangeReasonLine(partnerName, placeName, Float.NaN);
        }
        return rangeReasonLine(partnerName, placeName, reach.distanceSu());
    }

    private static String partnerLabel(String name) {
        return name == null || name.trim().isEmpty() ? "напарник" : name.trim();
    }

    private static String placeLabel(String place) {
        return place == null ? "" : place.trim();
    }

    /**
     * The fighting side's verdict on our join. The pump already prints the outcome line, so this is
     * the state transition only — except that a refusal must also take the arena's "вступаю…" away,
     * which is exactly what {@link CoopBattleJoinPrompt#onVerdict} does.
     *
     * @return true when the prompt changed
     */
    public boolean onJoinResult(JoinResult result, long nowMillis) {
        if (result == null) {
            return false;
        }
        return prompt.onVerdict(result.outcome(), nowMillis);
    }

    /**
     * An R12 reinforcement verdict for one of this client's hulls. {@code GRANTED} /
     * {@code ALREADY_PRESENT} mean the hull is in the fight, which is the same news as
     * {@code JOINED}; a refusal changes nothing here (the pump's feed line explains it) and the
     * watchdog or the next press takes over.
     */
    public boolean onReinforceVerdict(CoopReinforcement.State state, long nowMillis) {
        if (state == null) {
            return false;
        }
        if (state == CoopReinforcement.State.GRANTED
                || state == CoopReinforcement.State.ALREADY_PRESENT) {
            return prompt.onVerdict(JoinOutcome.JOINED, nowMillis);
        }
        return false;
    }

    /**
     * The HUD action: press "Вступить".
     *
     * <p>Uses the offer this banner was raised from when there is one (the fighting side's ledger
     * answers it, and the join-once latch is keyed by that id, so a retry cannot deploy the fleet
     * twice). Without an offer — a battle discovered by the scan — the reply carries a stable
     * per-battle id, which is the same message on the wire and the same latch key on the other side.
     *
     * @return true when a join frame was actually sent
     */
    public boolean requestJoin() {
        return requestJoin(JoinChoice.JOIN_LIVE_COMBAT, CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY);
    }

    public boolean requestJoin(JoinChoice choice, CoopAllyDeployFilter.ShipScope scope) {
        long now = clock.getAsLong();
        if (!prompt.actionAvailable()) {
            CoopBattleJoinPrompt.Banner banner = prompt.activeBanner();
            String reason = banner == null || banner.reason().isEmpty()
                    ? "сейчас нельзя" : banner.reason();
            speakNow("Кооп: вступить нельзя — " + reason + ".", false);
            return false;
        }
        JoinChoice effective = choice == null ? JoinChoice.JOIN_LIVE_COMBAT : choice;
        CoopAllyDeployFilter.ShipScope effectiveScope = scope == null
                ? CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY : scope;
        if (!prompt.beginJoin(now)) {
            return false;
        }
        String offerId = prompt.offerId().isEmpty()
                ? "r13-join-" + prompt.battleId() : prompt.offerId();
        JoinReply reply = new JoinReply(offerId, "", effective, effectiveScope, "");
        boolean sent;
        try {
            sent = channel.sendJoinReply(reply);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleJoinPromptBridge.class, "Coop battle join reply failed", ex);
            sent = false;
        }
        if (!sent) {
            // No frame left the machine: put the banner back rather than wait out the watchdog.
            prompt.onVerdict(JoinOutcome.JOIN_FAILED, now);
            speakNow("Кооп: не удалось отправить запрос на вход в бой — попробуйте ещё раз.", true);
            return false;
        }
        speakNow("Кооп: вступаю в бой (" + (effective == JoinChoice.JOIN_LIVE_COMBAT
                ? "живое пилотирование" : "ИИ-союзник") + ", "
                + (effectiveScope == CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY
                ? "флагман" : "весь флот") + ")…", false);
        return true;
    }

    /** The battle ended (or this side has no business with it any more). */
    public boolean onBattleEnded() {
        boolean changed = prompt.onBattleEnded();
        observedBattle = null;
        battleLastSeenAtMillis = 0L;
        partnerPlayerId = "";
        raisedFromWire = false;
        wireBattleInLocalSystem = false;
        return changed;
    }

    /** A new session or a game load: nothing about the previous fight survives. */
    public void reset() {
        prompt.reset();
        observedBattle = null;
        battleLastSeenAtMillis = 0L;
        promptRaisedAtMillis = 0L;
        lastLocationKey = "";
        partnerPlayerId = "";
        raisedFromWire = false;
        wireBattleInLocalSystem = false;
    }

    // ---- world scan ----------------------------------------------------------------------------

    /** The sector as one read, or {@code null} when there is nothing to scan (menu, load, jump). */
    private World readWorld() {
        SectorAPI sector = Global.getSector();
        CampaignFleetAPI player = sector == null ? null : sector.getPlayerFleet();
        if (player == null) {
            return null;
        }
        LocationAPI location = player.getContainingLocation();
        String locationName = location == null ? "" : safeName(location);
        PartnerBattle partner = null;
        float nearestDistance = Float.MAX_VALUE;
        if (location != null) {
            for (CampaignFleetAPI fleet : location.getFleets()) {
                if (fleet == null || fleet == player) {
                    continue;
                }
                MemoryAPI memory = fleet.getMemoryWithoutUpdate();
                if (memory == null || !memory.getBoolean(CoopMirrorTags.PLAYER_MIRROR_TAG)) {
                    continue;
                }
                BattleAPI battle = fleet.getBattle();
                if (battle == null) {
                    continue;
                }
                String ownerId = memory.getString(CoopMirrorTags.PLAYER_MIRROR_OWNER_ID);
                if (ownerId == null || ownerId.isBlank()) {
                    continue;
                }
                float distance = distanceTo(player, fleet);
                if (distance < nearestDistance) {
                    nearestDistance = distance;
                    partner = new PartnerBattle(ownerId.trim(), names.nameOf(ownerId.trim()),
                            battleKey(ownerId.trim(), locationName), locationName,
                            distance, battle);
                }
            }
        }
        boolean inBattle = player.getBattle() != null;
        return new World(locationName, inBattle, partner);
    }

    /** One frame's reading of the sector. */
    private record World(String locationKey, boolean playerInBattle, PartnerBattle partnerBattle) {
    }

    /**
     * One banner per partner per system. Not per battle object: the offer that arrives on the wire
     * names an {@code offerId}, the local scan can only see a battle object, and both must converge
     * on the same banner — otherwise a fresh offer would silently replace the one being answered.
     * Consecutive battles between the same pair in the same system are separated by
     * {@link CoopBattleJoinPrompt#onBattleEnded()}, which the scan drives.
     */
    static String battleKey(String partnerId, String placeName) {
        String partner = partnerId == null ? "" : partnerId.trim();
        String place = placeName == null ? "" : placeName.trim();
        return "battle:" + (partner.isEmpty() ? "partner" : partner)
                + "@" + (place.isEmpty() ? "system" : place);
    }

    private static float distanceTo(CampaignFleetAPI a, CampaignFleetAPI b) {
        try {
            if (a.getLocation() == null || b.getLocation() == null) {
                return Float.MAX_VALUE;
            }
            return Misc.getDistance(a.getLocation(), b.getLocation());
        } catch (RuntimeException | LinkageError ex) {
            return Float.MAX_VALUE;
        }
    }

    private static String safeName(LocationAPI location) {
        try {
            String name = location.getName();
            return name == null ? "" : name.trim();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private String localLocationName() {
        try {
            SectorAPI sector = Global.getSector();
            CampaignFleetAPI player = sector == null ? null : sector.getPlayerFleet();
            LocationAPI location = player == null ? null : player.getContainingLocation();
            return location == null ? "" : safeName(location);
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private void speakNow(String line, boolean important) {
        try {
            channel.postFeed(line, important);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleJoinPromptBridge.class, "Coop battle join feed line failed", ex);
        }
    }
}
