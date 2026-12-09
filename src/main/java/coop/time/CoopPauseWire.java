package coop.time;

/**
 * R13: how the host's pause says <b>which cluster</b> it belongs to when it travels in
 * {@code TIME_SNAPSHOT.pausedBy}.
 *
 * <p>The snapshot carries one boolean for the shared clock, so without this the host pressing pause in
 * hyperspace froze a guest who was in a system - the second live-test complaint. The holder token is
 * the only free-form field already on the wire, so the cluster rides there as a suffix:
 *
 * <pre>{@code host#place:corvus}</pre>
 *
 * <p>A token with no suffix is the pre-R13 world (or any holder that is not the host's own press) and
 * means "applies everywhere", which is exactly how older peers behave.
 */
public final class CoopPauseWire {

    /** Separator that cannot occur in a holder token or a cluster key. */
    public static final char SEPARATOR = '#';

    private CoopPauseWire() {
    }

    /** The holder token a display wants: everything before the separator. */
    public static String token(String raw) {
        if (raw == null) {
            return "";
        }
        int at = raw.indexOf(SEPARATOR);
        return (at < 0 ? raw : raw.substring(0, at)).trim();
    }

    /** The cluster the pause was cast in, or {@code ""} when it applies everywhere. */
    public static String cluster(String raw) {
        if (raw == null) {
            return "";
        }
        int at = raw.indexOf(SEPARATOR);
        return at < 0 || at == raw.length() - 1 ? "" : raw.substring(at + 1).trim();
    }

    /** {@code token} stamped with {@code clusterKey}, or the bare token when there is no cluster. */
    public static String encode(String token, String clusterKey) {
        String base = token == null ? "" : token.trim();
        String cluster = clusterKey == null ? "" : clusterKey.trim();
        if (base.isEmpty() || cluster.isEmpty()) {
            return base;
        }
        return base + SEPARATOR + cluster;
    }

    /**
     * Whether a pause described by {@code raw} holds for a client sitting in {@code localCluster}.
     *
     * <p>An unscoped token applies everywhere (older peer, or a holder that is not the host's press);
     * an unknown local cluster (null/blank) also falls back to "applies", because refusing to pause
     * on a key we could not compute is worse than one extra frozen frame.
     */
    public static boolean appliesHere(String raw, String localCluster) {
        String cluster = cluster(raw);
        if (cluster.isEmpty()) {
            return true;
        }
        String local = localCluster == null ? "" : localCluster.trim();
        return local.isEmpty() || cluster.equals(local);
    }
}
