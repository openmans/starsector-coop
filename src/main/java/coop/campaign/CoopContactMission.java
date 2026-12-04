package coop.campaign;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static coop.util.CoopText.requireText;

/**
 * One contact-offered mission, as the <em>owner</em> of that mission sees it.
 *
 * <p><b>Why a journal and not the intel object.</b> An accepted contact mission is a concrete
 * {@code BaseHubMission} subclass (a delivery, a procurement, a spy-sat deployment …) generated from
 * the owner's own random seed, with its own intel page, triggers and engine objects. Serialising one
 * is not possible and rebuilding it on the partner would build a different mission. What the partner
 * can honestly receive is the visible result: which contact offered what, to whom, in which state,
 * with which reward, deadline and contact availability. {@code CoopContactMissionIntel} renders that
 * as a Coop entry in the partner's Intel screen, and nothing in this record ever pays a credit.
 *
 * <p><b>States.</b> {@link State#ACCEPTED} covers every live stage of the mission, because stage
 * text is carried separately and an intermediate stage is a detail, not an outcome. A finished
 * mission reports {@link State#COMPLETED} or {@link State#FAILED} (from
 * {@code BaseHubMission.getResult()}); {@link State#GONE} means the owner's intel entry has left the
 * intel manager (abandoned, expired, or pruned after its post-completion delay), and it is the
 * instruction to remove the mirror entry — it is never stored as a live entry.
 *
 * <p><b>Revision.</b> Revisions are the only ordering authority. They are minted monotonically by
 * the sender (wall clock, bumped past the previous value, so two events in one millisecond still
 * order) and survive a session or a reload, which is what makes a reliable-service replay, a host
 * relay to a second guest, and a snapshot reconcile idempotent. A record whose revision is not
 * newer than the stored one is ignored — that is also the reward dedupe: the same completion can
 * arrive twice and is counted once, by mission id.
 *
 * <p>Wire format: one {@link CoopDelimited} record line ({@link #FIELD_COUNT} fields), carried
 * either alone ({@code CONTACT_MISSION}) or in a counted set ({@code CONTACT_SYNC}, see
 * {@link #encodeSet(List)}).
 */
public record CoopContactMission(String missionId,
                                 String ownerPlayerId,
                                 String ownerName,
                                 String contactId,
                                 String contactName,
                                 String contactFactionId,
                                 String contactState,
                                 String marketId,
                                 String title,
                                 State state,
                                 int credits,
                                 int xp,
                                 long deadlineDays,
                                 long revision,
                                 String stage) {

    /** What the owner's client observed about this mission. */
    public enum State {
        /** Live: accepted and not yet resolved. Any stage of the mission. */
        ACCEPTED,
        /** The owner's mission result says success. */
        COMPLETED,
        /** The owner's mission result says failure. */
        FAILED,
        /** The owner's intel entry is gone; remove the mirror entry. Never stored. */
        GONE
    }

    /** Fields per encoded line. */
    public static final int FIELD_COUNT = 15;

    /** {@link #deadlineDays()} value meaning "the engine gave no readable time limit". */
    public static final long UNKNOWN_DEADLINE = -1L;

    public CoopContactMission {
        missionId = requireText(missionId, "missionId");
        ownerPlayerId = requireText(ownerPlayerId, "ownerPlayerId");
        ownerName = CoopDelimited.normalize(ownerName);
        contactId = CoopDelimited.normalize(contactId);
        contactName = CoopDelimited.normalize(contactName);
        contactFactionId = CoopDelimited.normalize(contactFactionId);
        contactState = CoopDelimited.normalize(contactState);
        marketId = CoopDelimited.normalize(marketId);
        title = CoopDelimited.normalize(title);
        state = Objects.requireNonNull(state, "state");
        // A peer cannot talk us into a negative payout or a revision that would wedge the ledger.
        credits = Math.max(0, credits);
        xp = Math.max(0, xp);
        deadlineDays = deadlineDays < 0 ? UNKNOWN_DEADLINE : deadlineDays;
        revision = Math.max(1L, revision);
        stage = CoopDelimited.normalize(stage);
    }

    public boolean isGone() {
        return state == State.GONE;
    }

    public boolean isFinished() {
        return state == State.COMPLETED || state == State.FAILED;
    }

    public boolean hasKnownDeadline() {
        return deadlineDays != UNKNOWN_DEADLINE;
    }

    /** The same mission in another state, e.g. a live record re-labelled {@link State#GONE}. */
    public CoopContactMission withState(State newState) {
        return new CoopContactMission(missionId, ownerPlayerId, ownerName, contactId, contactName,
                contactFactionId, contactState, marketId, title, newState, credits, xp,
                deadlineDays, revision, stage);
    }

    /** The same mission with a fresh revision, minted by the watcher when it emits a change. */
    public CoopContactMission withRevision(long newRevision) {
        return new CoopContactMission(missionId, ownerPlayerId, ownerName, contactId, contactName,
                contactFactionId, contactState, marketId, title, state, credits, xp,
                deadlineDays, newRevision, stage);
    }

    /** The same mission attributed to a display name, stamped by the sender on the way out. */
    public CoopContactMission withOwner(String newOwnerPlayerId, String newOwnerName) {
        return new CoopContactMission(missionId, newOwnerPlayerId, newOwnerName, contactId,
                contactName, contactFactionId, contactState, marketId, title, state, credits, xp,
                deadlineDays, revision, stage);
    }

    /**
     * Everything except {@link #revision}. The watcher's change test uses this, so a poll that
     * re-reads an unchanged mission does not mint a revision and wake the partner's UI every second.
     */
    public boolean sameContent(CoopContactMission other) {
        return other != null
                && missionId.equals(other.missionId)
                && ownerPlayerId.equals(other.ownerPlayerId)
                && ownerName.equals(other.ownerName)
                && contactId.equals(other.contactId)
                && contactName.equals(other.contactName)
                && contactFactionId.equals(other.contactFactionId)
                && contactState.equals(other.contactState)
                && marketId.equals(other.marketId)
                && title.equals(other.title)
                && state == other.state
                && credits == other.credits
                && xp == other.xp
                && deadlineDays == other.deadlineDays
                && stage.equals(other.stage);
    }

    public String encode() {
        return CoopDelimited.field(missionId)
                + '|' + CoopDelimited.field(ownerPlayerId)
                + '|' + CoopDelimited.field(ownerName)
                + '|' + CoopDelimited.field(contactId)
                + '|' + CoopDelimited.field(contactName)
                + '|' + CoopDelimited.field(contactFactionId)
                + '|' + CoopDelimited.field(contactState)
                + '|' + CoopDelimited.field(marketId)
                + '|' + CoopDelimited.field(title)
                + '|' + state.name()
                + '|' + credits
                + '|' + xp
                + '|' + deadlineDays
                + '|' + revision
                + '|' + CoopDelimited.field(stage);
    }

    public static CoopContactMission decode(String encoded) {
        Objects.requireNonNull(encoded, "encoded");
        List<String> f = CoopDelimited.split(encoded);
        if (f.size() != FIELD_COUNT) {
            // Reject, never shift: a peer running a different record shape must fail loudly instead
            // of decoding fields into the wrong slots.
            throw new IllegalArgumentException("Expected " + FIELD_COUNT
                    + " contact mission fields, got " + f.size());
        }
        return new CoopContactMission(f.get(0), f.get(1), f.get(2), f.get(3), f.get(4), f.get(5),
                f.get(6), f.get(7), f.get(8), State.valueOf(f.get(9)),
                Integer.parseInt(f.get(10).trim()),
                Integer.parseInt(f.get(11).trim()),
                Long.parseLong(f.get(12).trim()),
                Long.parseLong(f.get(13).trim()),
                f.get(14));
    }

    /** Counted, newline-separated set; the shape every list-bearing Phase 12 payload uses. */
    public static String encodeSet(List<CoopContactMission> missions) {
        StringBuilder out = new StringBuilder(64 + (missions == null ? 0 : missions.size()) * 80);
        out.append(missions == null ? 0 : missions.size());
        if (missions != null) {
            for (CoopContactMission mission : missions) {
                if (mission != null) {
                    out.append('\n').append(mission.encode());
                }
            }
        }
        return out.toString();
    }

    public static List<CoopContactMission> decodeSet(String encoded) {
        Objects.requireNonNull(encoded, "encoded");
        String[] lines = encoded.split("\n", -1);
        int count = Integer.parseInt(lines[0].trim());
        if (count < 0 || lines.length - 1 < count) {
            throw new IllegalArgumentException("Declared " + count + " contact missions but only "
                    + (lines.length - 1) + " record lines present");
        }
        List<CoopContactMission> missions = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            missions.add(decode(lines[i + 1]));
        }
        return missions;
    }
}
