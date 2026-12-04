package coop.ui;

import java.awt.Color;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.ui.SectorMapAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;

import coop.campaign.CoopContactMission;
import coop.util.CoopIntelFacts;
import coop.util.CoopLog;

/**
 * The partner's view of one contact mission they took: a Coop-owned intel entry under Contacts and
 * Missions.
 *
 * <p><b>Informational only.</b> Opening it shows the contact, the job, the reward and the deadline
 * as the owner's client reported them; there are no accept/abandon buttons and no payout. The owner
 * was paid by their own engine when the mission ended, and this mirror exists so the other player
 * can see what their partner is doing and how it ended — not so the reward can happen twice.
 *
 * <p><b>One entry per mission.</b> The entry appears when the owner accepts, updates when the
 * mission ends or its contact availability/deadline moves, and is removed when the owner's own intel
 * entry leaves their manager. Identity is {@code (ownerPlayerId, missionId)}: the same mission id
 * from another player in a three-seat session is a different entry.
 *
 * <p><b>Save shape.</b> Strings, ints and one long, exactly like the other mirrored coop intel: the
 * object is XStream-serialised into the guest's save without running constructors, so an enum field
 * or a live engine reference would be one refactor away from breaking loads. The state is parsed by
 * name, defensively.
 *
 * <p><b>Lifecycle.</b> A live session touches every entry on each reconcile, and
 * {@link #advanceImpl} ends an entry that has gone {@link #STALE_DAYS} campaign days without one —
 * the backstop for a save taken mid-session and loaded solo after a crash.
 */
public class CoopContactMissionIntel extends BaseIntelPlugin implements CoopIntelFacts {

    /** In-game days without a coop touch before the entry removes itself. */
    public static final float STALE_DAYS = 10f;

    private String missionId;
    private String ownerPlayerId;
    private String ownerName;
    private String contactId;
    private String contactName;
    private String contactFactionId;
    private String contactState;
    private String marketId;
    private String title;
    private String stateName;
    private int credits;
    private int xp;
    private long deadlineDays;
    private long revision;
    private String stage;
    private long lastTouchedTimestamp;

    public CoopContactMissionIntel(CoopContactMission record) {
        assign(record);
        // Same reason as CoopExpeditionWarningIntel: BaseIntelPlugin does not register itself as a
        // script, so without this advanceImpl (and with it the staleness timer) would never run.
        SectorAPI sector = Global.getSector();
        if (sector != null) {
            sector.addScript(this);
        }
    }

    public final void update(CoopContactMission record) {
        if (record != null) {
            assign(record);
        }
    }

    /** Refreshes the staleness timer without changing the mirrored facts. */
    public final void touch() {
        lastTouchedTimestamp = clockTimestamp();
    }

    private void assign(CoopContactMission record) {
        if (record == null) {
            return;
        }
        this.missionId = record.missionId();
        this.ownerPlayerId = record.ownerPlayerId();
        this.ownerName = record.ownerName();
        this.contactId = record.contactId();
        this.contactName = record.contactName();
        this.contactFactionId = record.contactFactionId();
        this.contactState = record.contactState();
        this.marketId = record.marketId();
        this.title = record.title();
        this.stateName = record.state().name();
        this.credits = record.credits();
        this.xp = record.xp();
        this.deadlineDays = record.deadlineDays();
        this.revision = record.revision();
        this.stage = record.stage();
        this.lastTouchedTimestamp = clockTimestamp();
    }

    public CoopContactMission toRecord() {
        return new CoopContactMission(missionId(), ownerPlayerId(), nonNull(ownerName),
                nonNull(contactId), nonNull(contactName), nonNull(contactFactionId),
                nonNull(contactState), nonNull(marketId), nonNull(title), state(),
                credits, xp, deadlineDays, revision, nonNull(stage));
    }

    public String missionId() {
        return missionId == null ? "" : missionId;
    }

    public String ownerPlayerId() {
        return ownerPlayerId == null ? "" : ownerPlayerId;
    }

    public String ownerDisplayName() {
        return ownerName == null || ownerName.isEmpty() ? ownerPlayerId() : ownerName;
    }

    public CoopContactMission.State state() {
        return parseState(stateName);
    }

    public boolean isFinished() {
        return state() == CoopContactMission.State.COMPLETED
                || state() == CoopContactMission.State.FAILED;
    }

    static CoopContactMission.State parseState(String raw) {
        if (raw == null) {
            return CoopContactMission.State.ACCEPTED;
        }
        try {
            return CoopContactMission.State.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return CoopContactMission.State.ACCEPTED;
        }
    }

    @Override
    public Map<String, Object> intelFacts() {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("kind", "CONTACT_MISSION");
        facts.put("missionId", missionId());
        facts.put("ownerPlayerId", ownerPlayerId());
        facts.put("ownerName", nonNull(ownerName));
        facts.put("contactId", nonNull(contactId));
        facts.put("contactName", nonNull(contactName));
        facts.put("contactState", nonNull(contactState));
        facts.put("marketId", nonNull(marketId));
        facts.put("state", state().name());
        facts.put("credits", credits);
        facts.put("xp", xp);
        facts.put("deadlineDays", deadlineDays);
        return facts;
    }

    // ---- Self-expire ---------------------------------------------------------------------------

    public static boolean shouldSelfExpire(float daysSinceTouch) {
        return daysSinceTouch >= STALE_DAYS;
    }

    @Override
    protected void advanceImpl(float amount) {
        if (isEnding() || isEnded()) {
            return;
        }
        try {
            if (lastTouchedTimestamp == 0L) {
                lastTouchedTimestamp = clockTimestamp();
                return;
            }
            if (shouldSelfExpire(daysSinceTouched())) {
                CoopLog.info(CoopContactMissionIntel.class, "Coop contact mission mirror for "
                        + missionId() + " expired: no session update in " + STALE_DAYS + " days");
                endImmediately();
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopContactMissionIntel.class,
                    "Failed to advance a coop contact mission mirror; ending it", ex);
            endImmediately();
        }
    }

    float daysSinceTouched() {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getClock() == null) {
            return 0f;
        }
        return sector.getClock().getElapsedDaysSince(lastTouchedTimestamp);
    }

    private static long clockTimestamp() {
        try {
            SectorAPI sector = Global.getSector();
            return sector == null || sector.getClock() == null ? 0L : sector.getClock().getTimestamp();
        } catch (RuntimeException | LinkageError ex) {
            return 0L;
        }
    }

    @Override
    protected void notifyEnded() {
        SectorAPI sector = Global.getSector();
        if (sector != null) {
            sector.removeScript(this);
        }
    }

    // ---- Rendering -----------------------------------------------------------------------------

    @Override
    public String getName() {
        String contact = nonNull(contactName);
        String job = nonNull(title);
        if (contact.isEmpty()) {
            return job.isEmpty() ? "Contact mission" : job;
        }
        return job.isEmpty() ? contact : contact + " - " + job;
    }

    @Override
    protected void addBulletPoints(TooltipMakerAPI info, ListInfoMode mode, boolean isUpdate,
                                   Color tc, float initPad) {
        float pad = initPad;
        info.addPara(stateLine(), tc, pad);
        pad = 0f;
        if (credits > 0 || xp > 0) {
            info.addPara("Reward: %s", pad, Misc.getHighlightColor(), rewardLine());
            pad = 0f;
        }
        if (!deadlineFormat().isEmpty()) {
            if (deadlineFormat().contains("%s")) {
                info.addPara(deadlineFormat(), pad, Misc.getHighlightColor(), deadlineValue());
            } else {
                info.addPara(deadlineLine(), tc, pad);
            }
            pad = 0f;
        }
        String availability = contactAvailabilityLine();
        if (!availability.isEmpty()) {
            info.addPara(availability, tc, pad);
        }
    }

    @Override
    public void createSmallDescription(TooltipMakerAPI info, float width, float height) {
        float pad = 10f;
        info.addPara("Reported by your partner's client. The mission runs, and its reward is paid,"
                + " on their machine; this entry is a mirror and pays nothing here.", pad);
        String contact = nonNull(contactName);
        if (!contact.isEmpty()) {
            info.addPara("Contact: %s", pad, Misc.getHighlightColor(), contact);
        }
        String market = marketDisplayName();
        if (!market.isEmpty()) {
            info.addPara("Location: %s", pad, Misc.getHighlightColor(), market);
        }
        String availability = contactStateLabel();
        if (!availability.isEmpty()) {
            info.addPara("Contact status: %s.", pad, Misc.getHighlightColor(), availability);
        }
        info.addPara(stateFormat(), pad, Misc.getHighlightColor(), ownerDisplayName());
        if (credits > 0 || xp > 0) {
            info.addPara("Reward: %s (paid to %s only)", pad, Misc.getHighlightColor(),
                    rewardLine(), ownerDisplayName());
        }
        if (!deadlineFormat().isEmpty()) {
            if (deadlineFormat().contains("%s")) {
                info.addPara(deadlineFormat(), pad, Misc.getHighlightColor(), deadlineValue());
            } else {
                info.addPara(deadlineLine(), pad);
            }
        }
        String stageText = nonNull(stage);
        if (!stageText.isEmpty() && !isFinished()) {
            info.addPara("Current stage: %s", pad, Misc.getHighlightColor(), stageText);
        }
    }

    /** "Accepted by X" / "Completed by X" / "Failed for X" — rendered. */
    String stateLine() {
        return stateFormat().replace("%s", ownerDisplayName());
    }

    /** The same line with a {@code %s} where the owner goes, for highlighting paths. */
    String stateFormat() {
        return switch (state()) {
            case ACCEPTED -> "Accepted by %s.";
            case COMPLETED -> "Completed by %s.";
            case FAILED -> "Failed for %s.";
            case GONE -> "No longer in %s's intel.";
        };
    }

    String rewardLine() {
        StringBuilder out = new StringBuilder();
        if (credits > 0) {
            out.append(Misc.getWithDGS(credits)).append(credits == 1 ? " credit" : " credits");
        }
        if (xp > 0) {
            if (out.length() > 0) {
                out.append(", ");
            }
            out.append(Misc.getWithDGS(xp)).append(" XP");
        }
        return out.toString();
    }

    String deadlineFormat() {
        if (deadlineDays < 0) {
            return "";
        }
        if (deadlineDays == 0) {
            return "Time limit: due now.";
        }
        return "Time limit: %s" + (deadlineDays == 1 ? " day left." : " days left.");
    }

    String deadlineLine() {
        String format = deadlineFormat();
        if (format.isEmpty()) {
            return "";
        }
        return format.contains("%s") ? format.replace("%s", deadlineValue()) : format;
    }

    String deadlineValue() {
        return String.valueOf(deadlineDays);
    }

    String contactAvailabilityLine() {
        String label = contactStateLabel();
        if (label.isEmpty()) {
            return "";
        }
        return "Contact status: " + label + ".";
    }

    String contactStateLabel() {
        return switch (nonNull(contactState)) {
            case "PRIORITY" -> "priority contact";
            case "NON_PRIORITY" -> "available";
            case "POTENTIAL" -> "potential contact";
            case "SUSPENDED" -> "suspended";
            case "LOST_CONTACT", "LOST_CONTACT_DECIV" -> "contact lost";
            default -> "";
        };
    }

    @Override
    public Set<String> getIntelTags(SectorMapAPI map) {
        Set<String> tags = super.getIntelTags(map);
        tags.add(Tags.INTEL_CONTACTS);
        tags.add(Tags.INTEL_MISSIONS);
        // One "Coop" tab for every coop-owned entry, the same convention Phase 20.6 set.
        tags.add(CoopSessionIntel.TAG_COOP);
        if (contactFactionId != null && !contactFactionId.isEmpty()) {
            tags.add(contactFactionId);
        }
        return tags;
    }

    @Override
    public String getSortString() {
        return "Contact Mission";
    }

    @Override
    public String getIcon() {
        try {
            FactionAPI faction = contactFaction();
            String crest = faction == null ? null : faction.getCrest();
            return crest == null || crest.isEmpty() ? null : crest;
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    @Override
    public FactionAPI getFactionForUIColors() {
        FactionAPI faction = contactFaction();
        return faction == null ? super.getFactionForUIColors() : faction;
    }

    /** Puts the entry on the map at the contact's market, when this engine has the same market. */
    @Override
    public SectorEntityToken getMapLocation(SectorMapAPI map) {
        MarketAPI market = contactMarket();
        return market == null ? null : market.getPrimaryEntity();
    }

    private FactionAPI contactFaction() {
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null || contactFactionId == null || contactFactionId.isEmpty()) {
                return null;
            }
            return sector.getFaction(contactFactionId);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private MarketAPI contactMarket() {
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null || sector.getEconomy() == null
                    || marketId == null || marketId.isEmpty()) {
                return null;
            }
            return sector.getEconomy().getMarket(marketId);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private String marketDisplayName() {
        MarketAPI market = contactMarket();
        if (market != null && market.getName() != null && !market.getName().isEmpty()) {
            return market.getName();
        }
        return "";
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }
}
