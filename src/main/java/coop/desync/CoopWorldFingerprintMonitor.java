package coop.desync;

import coop.desync.CoopWorldFingerprint.Fingerprint;

import java.util.Objects;

/**
 * R4-2: decides whether a received world fingerprint is worth telling the player about.
 *
 * <p><b>Why this is separate from the hash.</b> The hash answers "are the worlds identical"; this
 * class answers "does the player need another line about it". Those are different questions, and the
 * second one is where a diagnostic turns into spam: a missing colony stays missing, so a naive
 * detector would write the same warning every 30 s for the rest of the session. The rules here are:
 * <ul>
 *   <li>a matching sample resets everything and writes nothing;</li>
 *   <li>a mismatch is reported at most once per {@link #REPORT_INTERVAL_MILLIS} (two minutes);</li>
 *   <li>after {@link #MAX_CONSECUTIVE_MISMATCHES} mismatched samples in a row the monitor goes
 *       silent for the rest of the session - the first lines are enough to find the log, and a
 *       permanently diverged world would otherwise fill it;</li>
 *   <li>an NPC-only difference has to be seen twice before it is reported. NPC counts are the one
 *       volatile component (a fleet jumping in or a mirror set arriving one frame late), so a single
 *       sample naming them is a suspicion, not yet a diagnosis.</li>
 * </ul>
 *
 * <p>Pure and engine-free, so all of the above is unit-tested by advancing a fake clock rather than
 * by waiting two minutes in a live campaign.
 */
public final class CoopWorldFingerprintMonitor {

    /** Minimum spacing between two written reports, even while the world stays diverged. */
    public static final long REPORT_INTERVAL_MILLIS = 120_000L;

    /** How many mismatched samples in a row are tolerated before the monitor stops writing. */
    public static final int MAX_CONSECUTIVE_MISMATCHES = 3;

    /** What {@link #observe} decided. Only {@link Status#REPORT} writes a log line or a feed line. */
    public enum Status {
        /** The comparable world is identical; nothing is written. */
        MATCH,
        /** A difference worth reporting, not suppressed by the throttle. */
        REPORT,
        /** A difference seen, but the throttle or the NPC confirmation rule held it back. */
        SUPPRESSED,
        /** Three mismatched samples in a row already happened; this session will not write again. */
        SILENCED
    }

    /**
     * One decision. {@code component} is null for {@link Status#MATCH}; the hashes are the two
     * fingerprints that were compared, echoed so the caller does not have to re-read its fields.
     */
    public record Decision(Status status, String component, String localHash, String remoteHash) {
        public boolean reported() {
            return status == Status.REPORT;
        }
    }

    private long lastReportAtMillis = Long.MIN_VALUE;
    private int consecutiveMismatches;
    private boolean silenced;
    private boolean npcPendingConfirmation;

    /**
     * Compares one received sample with the local capture and returns the decision. Never throws for
     * a null fingerprint: a sample that could not be read is {@link Status#MATCH} (nothing to say).
     *
     * @param localSystemId  the local player's location key, or null when it could not be read
     * @param remoteSystemId the peer's location key from the message
     * @param nowMillis      the pump's wall clock
     */
    public Decision observe(Fingerprint local, String localSystemId,
                            Fingerprint remote, String remoteSystemId, long nowMillis) {
        if (local == null || remote == null) {
            return new Decision(Status.MATCH, null, hash(local), hash(remote));
        }
        boolean sameSystem = localSystemId != null && localSystemId.equals(remoteSystemId);
        String component = CoopWorldFingerprint.firstDifference(local, remote, sameSystem);
        if (component == null) {
            consecutiveMismatches = 0;
            npcPendingConfirmation = false;
            return new Decision(Status.MATCH, null, local.hash(), remote.hash());
        }
        consecutiveMismatches++;
        if (silenced || consecutiveMismatches > MAX_CONSECUTIVE_MISMATCHES) {
            silenced = true;
            return new Decision(Status.SILENCED, component, local.hash(), remote.hash());
        }
        if (CoopWorldFingerprint.COMPONENT_NPC.equals(component)) {
            if (!npcPendingConfirmation) {
                npcPendingConfirmation = true;
                return new Decision(Status.SUPPRESSED, component, local.hash(), remote.hash());
            }
        } else {
            npcPendingConfirmation = false;
        }
        if (lastReportAtMillis != Long.MIN_VALUE
                && nowMillis - lastReportAtMillis < REPORT_INTERVAL_MILLIS) {
            return new Decision(Status.SUPPRESSED, component, local.hash(), remote.hash());
        }
        lastReportAtMillis = nowMillis;
        return new Decision(Status.REPORT, component, local.hash(), remote.hash());
    }

    /** Forgets everything. Called when the pump sees a new session id, never mid-session. */
    public void reset() {
        lastReportAtMillis = Long.MIN_VALUE;
        consecutiveMismatches = 0;
        silenced = false;
        npcPendingConfirmation = false;
    }

    /** Whether the three-strike rule has latched; test/bridge read. */
    public boolean silenced() {
        return silenced;
    }

    /** Mismatched samples seen in a row; test/bridge read. */
    public int consecutiveMismatches() {
        return consecutiveMismatches;
    }

    private static String hash(Fingerprint fingerprint) {
        return fingerprint == null ? "" : Objects.toString(fingerprint.hash(), "");
    }
}
