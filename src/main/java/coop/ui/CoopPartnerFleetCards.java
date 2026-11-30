package coop.ui;

import java.util.List;
import java.util.Locale;

/**
 * R6.4: which of the partner mirrors can be shown as native cards, and the two lines of text the
 * cards carry.
 *
 * <p><b>Why a separate choice at all.</b> A host can have up to three guests, so "the partner
 * mirror" is not one object: there is one per connected player, and only the ones standing in the
 * <em>local player's own location</em> can be shown as cards that mean anything next to the system
 * the observer is looking at. The selection rule therefore lives here, engine-free, instead of
 * inside the pump's frame: the pump builds {@link Candidate}s from live fleets and this class answers
 * which one a press of F9 or the Intel button should open.
 *
 * <p><b>What counts as usable.</b> A live fleet handle, at least one member, and the same containing
 * location as the local player. A mirror that is alive but empty is a fleet mid-wipe (the empty
 * roster guard keeps the last ships on screen, but a freshly created one can exist for a frame), and
 * a mirror in another system is exactly the case the feed line names instead of opening a window
 * that shows a fleet the observer cannot see.
 *
 * <p><b>Preferred partner first, then order.</b> With several guests in the same system the two-player
 * case (one guest, or the host) picks the session's remote partner; any other combination takes the
 * first usable candidate in the pump's stable guest order, so the same press always opens the same
 * fleet instead of a choice that flickers between frames.
 *
 * <p>Pure by construction: the fleet handle is carried as {@link Object} and never touched, which is
 * what lets the choice, the title and the caption be unit-tested with no engine.
 */
public final class CoopPartnerFleetCards {

    /**
     * One mirror as this side can describe it.
     *
     * @param playerId          the owner's player id, the same id the session routes on
     * @param partnerName       the display name to put in the card header; blank falls back
     * @param fleet             the live engine fleet (never dereferenced here), or null
     * @param memberCount       ships in the mirror's roster, as last built
     * @param systemName        the name of the location the mirror is in
     * @param x                 the mirror's campaign position
     * @param y                 as above
     * @param inCurrentLocation whether that location is the local player's own
     */
    public record Candidate(String playerId, String partnerName, Object fleet, int memberCount,
                            String systemName, float x, float y, boolean inCurrentLocation) {

        public Candidate {
            playerId = playerId == null ? "" : playerId.trim();
            partnerName = partnerName == null ? "" : partnerName.trim();
            systemName = systemName == null ? "" : systemName.trim();
            memberCount = Math.max(0, memberCount);
        }

        /** A candidate the cards can actually be opened on. */
        public boolean isUsable() {
            return fleet != null && inCurrentLocation && memberCount > 0;
        }
    }

    /** The feed line a press posts when there is nothing to open. */
    public static String noFleetLine() {
        return CoopUiLang.tr(
                "Your partner's fleet is not in this system right now.",
                "Флот напарника сейчас не в этой системе.");
    }

    /**
     * The fleet a press should show, or null.
     *
     * @param candidates        every mirror this side knows about; null and blank entries are ignored
     * @param preferredPlayerId the session's remote partner, tried first; blank means "no preference"
     */
    public static Candidate pick(List<Candidate> candidates, String preferredPlayerId) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        String preferredId = preferredPlayerId == null ? "" : preferredPlayerId.trim();
        Candidate preferred = null;
        Candidate first = null;
        for (Candidate candidate : candidates) {
            if (candidate == null || !candidate.isUsable()) {
                continue;
            }
            if (first == null) {
                first = candidate;
            }
            if (preferred == null && !preferredId.isEmpty()
                    && preferredId.equals(candidate.playerId())) {
                preferred = candidate;
            }
        }
        return preferred != null ? preferred : first;
    }

    /** The card header: the partner's name, with a neutral fallback when the session has none. */
    public static String title(Candidate candidate) {
        if (candidate != null && !candidate.partnerName().isEmpty()) {
            return candidate.partnerName();
        }
        return CoopUiLang.tr("Partner's fleet", "Флот напарника");
    }

    /**
     * The one-line description under the header: ship count, system and position. Deliberately short
     * — the engine's card already lists every hull, and this line only has to answer "whose fleet and
     * where" at a glance.
     */
    public static String caption(Candidate candidate) {
        if (candidate == null) {
            return "";
        }
        String system = candidate.systemName().isEmpty()
                ? CoopUiLang.tr("unknown system", "неизвестная система")
                : candidate.systemName();
        long x = Math.round(candidate.x());
        long y = Math.round(candidate.y());
        return CoopUiLang.tr(
                candidate.memberCount() + " ships · " + system + " · (" + x + ", " + y + ")",
                "Кораблей: " + candidate.memberCount() + " · " + system + " · (" + x + ", " + y + ")");
    }

    /** Short branch-name helper for the pump's diagnostics line; never translated. */
    public static String describe(Candidate candidate) {
        if (candidate == null) {
            return "none";
        }
        return String.format(Locale.ROOT, "%s/%d/%s", candidate.playerId(), candidate.memberCount(),
                candidate.inCurrentLocation() ? "here" : "elsewhere");
    }

    private CoopPartnerFleetCards() {
    }
}
