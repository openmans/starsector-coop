package coop.launcher;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Asks GitHub whether there is a newer release than the build that is running.
 *
 * <p>This exists for one reason: a co-op session needs both players on the same build, and the
 * failure mode when they are not is a desync that looks like a bug in the mod. The check is
 * advisory in the strongest sense - every failure path (offline, no release published yet, rate
 * limited, a body that does not parse) lands on a neutral row that says so and never touches the
 * Launch button. A launcher that refuses to start the game because api.github.com is down would be
 * worse than no check at all.
 *
 * <p>Check order:
 * <ol>
 *   <li>{@link #RELEASES_URL} ({@code /releases/latest}) — stable GitHub release.</li>
 *   <li>{@link #RELEASES_LIST_URL} ({@code /releases?per_page=5}) — consulted when no final
 *       release exists yet, and always on the experimental channel, because that is the only
 *       endpoint that returns pre-releases.</li>
 *   <li>{@link #MASTER_VERSION_URL} ({@code raw.githubusercontent.com/.../coop.version}) —
 *       fallback on HTTP 404 or GitHub API rate limits (403/429, common behind CGNAT), since raw
 *       file fetches do not consume the 60 req/hr unauthenticated REST API quota.</li>
 * </ol>
 *
 * <p>Nothing is sent: a bare GET with no body. The 5 s timeouts keep a startup from hanging on a
 * captive portal that accepts the connection and then says nothing.
 *
 * <p><b>Channels.</b> A stable player must never be offered a pre-release, so the stable channel
 * only accepts releases GitHub does not mark as {@code prerelease} and whose tag is not an
 * {@code -exp.N} build. The experimental channel accepts both: stable releases always, and
 * pre-releases cut from the {@code experimental} branch. GitHub's {@code /releases/latest} never
 * returns a pre-release, so the experimental channel always also consults {@code /releases}; a
 * stable release of the same number is treated as the promotion of that exp line, so turning the
 * switch off never offers a downgrade back onto a pre-release.
 */
public final class CoopUpdateCheck {

    /** The release the launcher is built from. */
    public static final String RELEASES_URL =
            "https://api.github.com/repos/openmans/starsector-coop/releases/latest";

    /** Fallback when {@link #RELEASES_URL} returns 404 (for example, pre-release only). */
    public static final String RELEASES_LIST_URL =
            "https://api.github.com/repos/openmans/starsector-coop/releases?per_page=5";

    /** Fallback when no release is published yet or {@code api.github.com} rate-limits the IP. */
    public static final String MASTER_VERSION_URL =
            "https://raw.githubusercontent.com/openmans/starsector-coop/main/coop.version";

    /** Human-facing GitHub releases page used when a version source omits a download URL. */
    public static final String RELEASES_PAGE_URL =
            "https://github.com/openmans/starsector-coop/releases";

    /** Optional HTTPS endpoint override for custom forks or local verification. */
    public static final String UPDATE_URL_PROPERTY = "coop.updateUrl";

    private static final int TIMEOUT_MILLIS = 5000;

    /** GitHub's release JSON is small; anything larger than this is not the answer we asked for. */
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;

    public enum Kind {
        /** GitHub has a release newer than this build. */
        UPDATE_AVAILABLE,
        /** This build is the latest release, or newer than it. */
        UP_TO_DATE,
        /** The question could not be answered. Never a complaint about the install. */
        UNAVAILABLE
    }

    /**
     * Which release line this launcher follows. The launch channel is the player's choice
     * ({@code coop.experimental}); a stable player is never offered a pre-release.
     */
    public enum Channel {
        /** Only releases GitHub publishes as final. */
        STABLE,
        /** Stable releases plus the {@code -exp.N} pre-releases of the experimental branch. */
        EXPERIMENTAL;

        public static Channel forExperimental(boolean on) {
            return on ? EXPERIMENTAL : STABLE;
        }
    }

    /**
     * @param kind         what was concluded
     * @param version      the release version for the first two kinds, empty otherwise
     * @param url          the release page, empty unless there is one to open
     * @param reason       a few words for the unavailable row, empty otherwise
     * @param experimental true when the answered release is an experimental pre-release
     */
    public record Outcome(Kind kind, String version, String url, String reason,
                          boolean experimental) {
        public Outcome {
            version = version == null ? "" : version;
            url = url == null ? "" : url;
            reason = reason == null ? "" : reason;
        }

        /** Stable-channel outcome, for callers that predate channels. */
        public Outcome(Kind kind, String version, String url, String reason) {
            this(kind, version, url, reason, false);
        }

        static Outcome unavailable(String reason) {
            return new Outcome(Kind.UNAVAILABLE, "", "", reason, false);
        }
    }

    /**
     * A downloadable release archive discovered from GitHub Releases.
     *
     * @param digest GitHub's SHA-256 for the asset ({@code sha256:<hex>}), empty when the API did
     *               not publish one - an empty digest is a refusal for the auto-installer, never
     *               "skip the check"
     */
    public record ReleaseAsset(String version, String pageUrl, String zipUrl, String assetName,
                               String digest) {
        public ReleaseAsset {
            version = version == null ? "" : version;
            pageUrl = pageUrl == null ? "" : pageUrl;
            zipUrl = zipUrl == null ? "" : zipUrl;
            assetName = assetName == null ? "" : assetName;
            digest = digest == null ? "" : digest.trim();
        }

        /** An asset from a source that carries no digest (the raw {@code coop.version} fallback). */
        public ReleaseAsset(String version, String pageUrl, String zipUrl, String assetName) {
            this(version, pageUrl, zipUrl, assetName, "");
        }
    }

    /** One HTTP answer, separated out so tests never touch the network. */
    record Response(int status, String body) {
    }

    /** What {@link #fetch} does, as an interface a test can stand in for. */
    interface Fetcher {
        Response get(String url, String userAgent) throws IOException;
    }

    private CoopUpdateCheck() {
    }

    /** Runs the real check on the stable channel. Blocking; call it off the event dispatch thread. */
    public static Outcome check(String currentVersion) {
        return check(currentVersion, Channel.STABLE);
    }

    /** Runs the real check for a channel. Blocking; call it off the event dispatch thread. */
    public static Outcome check(String currentVersion, Channel channel) {
        Channel target = channel == null ? Channel.STABLE : channel;
        String override = System.getProperty(UPDATE_URL_PROPERTY, "").trim();
        if (!override.isEmpty()) {
            return check(currentVersion, target, override, CoopUpdateCheck::fetch);
        }
        return checkWithFallback(currentVersion, target, CoopUpdateCheck::fetch);
    }

    /**
     * Resolves the newest downloadable {@code coop-*.zip} release archive from GitHub
     * ({@code releases/latest} with fallback to {@code releases?per_page=5} for pre-releases).
     *
     * @throws IOException if GitHub cannot be reached or no release zip asset exists
     */
    public static ReleaseAsset resolveLatestAsset(String currentVersion) throws IOException {
        return resolveLatestAsset(currentVersion, Channel.STABLE);
    }

    /**
     * Resolves the newest downloadable archive for a channel. The stable channel never returns a
     * pre-release; the experimental channel also sees {@code -exp.N} pre-releases.
     *
     * @throws IOException if GitHub cannot be reached or no candidate archive exists
     */
    public static ReleaseAsset resolveLatestAsset(String currentVersion, Channel channel)
            throws IOException {
        return resolveLatestAsset(currentVersion, channel, CoopUpdateCheck::fetch);
    }

    static ReleaseAsset resolveLatestAsset(String currentVersion, Fetcher fetcher) throws IOException {
        return resolveLatestAsset(currentVersion, Channel.STABLE, fetcher);
    }

    static ReleaseAsset resolveLatestAsset(String currentVersion, Channel channel, Fetcher fetcher)
            throws IOException {
        Channel target = channel == null ? Channel.STABLE : channel;
        String agent = userAgent(currentVersion);
        // GitHub's /releases/latest never returns a pre-release, so the experimental channel reads
        // the list first. Stable keeps the old order: latest, then the list only as a fallback.
        if (target == Channel.EXPERIMENTAL) {
            Response list = null;
            try {
                list = fetcher.get(RELEASES_LIST_URL, agent);
            } catch (IOException ignored) {
                // /releases/latest may still answer; ask it before giving up.
            }
            if (list != null && list.status() == 200) {
                ReleaseAsset asset = parseReleaseListAsset(list.body(), target);
                if (asset != null) {
                    return asset;
                }
            }
            if (list != null && (list.status() == 403 || list.status() == 429)) {
                ReleaseAsset fallback = resolveDirectAssetFromVersionFile(agent, fetcher);
                if (fallback != null) {
                    return fallback;
                }
                throw new IOException("GitHub API rate limit (HTTP " + list.status()
                        + "). Try again later or open " + RELEASES_PAGE_URL);
            }
        }
        Response latest = fetcher.get(RELEASES_URL, agent);
        if (latest != null && latest.status() == 200) {
            ReleaseAsset asset = parseReleaseAsset(latest.body(), target);
            if (asset != null) {
                return asset;
            }
        }
        if (latest != null && (latest.status() == 403 || latest.status() == 429)) {
            ReleaseAsset fallback = resolveDirectAssetFromVersionFile(agent, fetcher);
            if (fallback != null) {
                return fallback;
            }
            throw new IOException("GitHub API rate limit (HTTP " + latest.status()
                    + "). Try again later or open " + RELEASES_PAGE_URL);
        }
        if (target == Channel.STABLE) {
            Response list = fetcher.get(RELEASES_LIST_URL, agent);
            if (list != null && list.status() == 200) {
                ReleaseAsset asset = parseReleaseListAsset(list.body(), target);
                if (asset != null) {
                    return asset;
                }
            }
        }
        ReleaseAsset fallback = resolveDirectAssetFromVersionFile(agent, fetcher);
        if (fallback != null) {
            return fallback;
        }
        int status = latest == null ? 0 : latest.status();
        throw new IOException("No downloadable coop-*.zip release found on GitHub"
                + (status > 0 ? " (HTTP " + status + ")" : ""));
    }

    /**
     * Fallback when GitHub's REST API is rate-limited (HTTP 403/429 on shared CGNAT IPs): reads
     * the canonical version from raw {@code coop.version} and builds the direct GitHub release
     * archive URL {@code https://github.com/openmans/starsector-coop/releases/download/v<v>/coop-<v>.zip}.
     */
    private static ReleaseAsset resolveDirectAssetFromVersionFile(String agent, Fetcher fetcher) {
        try {
            Response raw = fetcher.get(MASTER_VERSION_URL, agent);
            Outcome parsed = evaluateVersionFile("0.0.0", raw);
            if (parsed.kind() != Kind.UNAVAILABLE && !parsed.version().isEmpty()) {
                String version = parsed.version();
                String name = "coop-" + version + ".zip";
                String tagUrl = RELEASES_PAGE_URL + "/tag/v" + version;
                String zipUrl = RELEASES_PAGE_URL + "/download/v" + version + "/" + name;
                return new ReleaseAsset(version, tagUrl, zipUrl, name);
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return null;
    }

    /** Optional HTTPS override for a Russian translation zip asset. */
    public static final String RUSSIAN_URL_PROPERTY = "coop.ruUrl";

    /** Official Starsector 0.98.5a-RC9 Windows x64 Russian translation GitHub releases. */
    public static final String RUSSIAN_RELEASES_URL =
            "https://api.github.com/repos/mrsokol2552-source/starsector-ru-strategic/releases/latest";
    public static final String RUSSIAN_RELEASES_PAGE_URL =
            "https://github.com/mrsokol2552-source/starsector-ru-strategic/releases";
    public static final String RUSSIAN_DIRECT_URL =
            "https://github.com/mrsokol2552-source/starsector-ru-strategic/releases/latest/download/Starsector-RU-RC9-Windows-x64.zip";

    /**
     * Automatically resolves a Starsector 0.98.5a-RC9 Russian translation archive:
     * <ol>
     *   <li>{@code -Dcoop.ruUrl} explicit override when set.</li>
     *   <li>Any {@code *ru*.zip} asset attached directly to {@code openmans/starsector-coop}.</li>
     *   <li>Latest release of {@code mrsokol2552-source/starsector-ru-strategic} ({@code Starsector-RU-RC9-Windows-x64.zip}).</li>
     *   <li>Direct GitHub latest-download URL fallback (immune to GitHub REST API rate limits).</li>
     * </ol>
     */
    public static ReleaseAsset resolveLatestRussianAsset(String currentVersion) {
        return resolveLatestRussianAsset(currentVersion, CoopUpdateCheck::fetch);
    }

    static ReleaseAsset resolveLatestRussianAsset(String currentVersion, Fetcher fetcher) {
        String override = System.getProperty(RUSSIAN_URL_PROPERTY, "").trim();
        if (!override.isEmpty()) {
            String name = override.substring(override.lastIndexOf('/') + 1);
            if (name.isEmpty()) {
                name = "starsector-ru.zip";
            }
            return new ReleaseAsset("custom", RELEASES_PAGE_URL, override, name);
        }
        String agent = userAgent(currentVersion);
        try {
            Response latest = fetcher.get(RELEASES_URL, agent);
            if (latest != null && latest.status() == 200) {
                ReleaseAsset asset = extractRussianAsset(new JSONObject(latest.body()));
                if (asset != null) {
                    return asset;
                }
            }
            Response ruLatest = fetcher.get(RUSSIAN_RELEASES_URL, agent);
            if (ruLatest != null && ruLatest.status() == 200) {
                ReleaseAsset asset = extractRussianAsset(new JSONObject(ruLatest.body()));
                if (asset != null) {
                    return asset;
                }
            }
        } catch (Exception ignored) {
        }
        return new ReleaseAsset("rc9", RUSSIAN_RELEASES_PAGE_URL, RUSSIAN_DIRECT_URL,
                "Starsector-RU-RC9-Windows-x64.zip");
    }

    static ReleaseAsset extractRussianAsset(JSONObject release) {
        if (release == null) {
            return null;
        }
        String version = normalise(release.optString("tag_name", ""));
        String pageUrl = release.optString("html_url", RELEASES_PAGE_URL);
        JSONArray assets = release.optJSONArray("assets");
        if (assets == null) {
            return null;
        }
        for (int i = 0; i < assets.length(); i++) {
            JSONObject item = assets.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String name = item.optString("name", "").trim();
            String lower = name.toLowerCase(Locale.ROOT);
            String downloadUrl = item.optString("browser_download_url", "").trim();
            if (downloadUrl.isEmpty() || !lower.endsWith(".zip") || lower.startsWith("coop-")) {
                continue;
            }
            if (lower.contains("rus") || lower.contains("-ru") || lower.contains("_ru")
                    || lower.startsWith("ru-") || lower.startsWith("ru_")) {
                return new ReleaseAsset(version.isEmpty() ? "ru" : version, pageUrl, downloadUrl, name);
            }
        }
        return null;
    }

    static ReleaseAsset parseReleaseAsset(String jsonBody) {
        return parseReleaseAsset(jsonBody, Channel.STABLE);
    }

    /** Parses one release object, refusing it when it is not a candidate for the channel. */
    static ReleaseAsset parseReleaseAsset(String jsonBody, Channel channel) {
        try {
            JSONObject release = new JSONObject(jsonBody);
            return isCandidate(release, channel) ? extractAsset(release) : null;
        } catch (Exception ex) {
            return null;
        }
    }

    static ReleaseAsset parseReleaseListAsset(String jsonBody) {
        return parseReleaseListAsset(jsonBody, Channel.STABLE);
    }

    static ReleaseAsset parseReleaseListAsset(String jsonBody, Channel channel) {
        try {
            JSONArray array = new JSONArray(jsonBody);
            ReleaseAsset best = null;
            String bestVersion = "";
            for (int i = 0; i < array.length(); i++) {
                JSONObject release = array.optJSONObject(i);
                if (!isCandidate(release, channel)) {
                    continue;
                }
                // A release with no zip asset (source-only, or an upload in progress) must not
                // mask an older release that does have one.
                ReleaseAsset asset = extractAsset(release);
                if (asset == null) {
                    continue;
                }
                String version = displayVersion(release.optString("tag_name", ""));
                if (best == null || compareRelease(version, bestVersion, channel) > 0) {
                    best = asset;
                    bestVersion = version;
                }
            }
            return best;
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * The newest release in a {@code /releases} array that the channel accepts, or null. GitHub
     * orders by creation time, which is not version order (a hotfix can be cut after the next
     * pre-release), so every candidate is compared rather than trusting the first row.
     */
    private static JSONObject selectBestRelease(JSONArray array, Channel channel) {
        JSONObject best = null;
        String bestTag = "";
        for (int i = 0; i < array.length(); i++) {
            JSONObject release = array.optJSONObject(i);
            if (!isCandidate(release, channel)) {
                continue;
            }
            String tag = release.optString("tag_name", "");
            String version = displayVersion(tag);
            if (best == null || compareRelease(version, bestTag, channel) > 0) {
                best = release;
                bestTag = version;
            }
        }
        return best;
    }

    private static ReleaseAsset extractAsset(JSONObject release) {
        if (release == null) {
            return null;
        }
        String version = displayVersion(release.optString("tag_name", ""));
        if (version.isEmpty()) {
            return null;
        }
        String pageUrl = release.optString("html_url", "");
        if (pageUrl.isEmpty()) {
            pageUrl = RELEASES_PAGE_URL;
        }
        JSONArray assets = release.optJSONArray("assets");
        if (assets == null) {
            return null;
        }
        ReleaseAsset fallbackZip = null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject item = assets.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String name = item.optString("name", "").trim();
            String downloadUrl = item.optString("browser_download_url", "").trim();
            String digest = item.optString("digest", "").trim();
            if (downloadUrl.isEmpty() || !name.toLowerCase(Locale.ROOT).endsWith(".zip")) {
                continue;
            }
            ReleaseAsset candidate = new ReleaseAsset(version, pageUrl, downloadUrl, name, digest);
            if (name.toLowerCase(Locale.ROOT).startsWith("coop-")) {
                return candidate;
            }
            if (fallbackZip == null) {
                fallbackZip = candidate;
            }
        }
        return fallbackZip;
    }

    /**
     * Runs the full GitHub check with automatic fallbacks:
     * {@code releases/latest} -> {@code releases?per_page=5} -> {@code raw/.../main/coop.version}.
     */
    static Outcome checkWithFallback(String currentVersion, Fetcher fetcher) {
        return checkWithFallback(currentVersion, Channel.STABLE, fetcher);
    }

    /**
     * Channel-aware full check. The stable channel keeps the old fallback order and never reads a
     * pre-release. The experimental channel must read the list even when {@code /releases/latest}
     * answered, because a pre-release is never the "latest" release: only the list can name a
     * newer {@code -exp.N} build.
     */
    static Outcome checkWithFallback(String currentVersion, Channel channel, Fetcher fetcher) {
        Channel target = channel == null ? Channel.STABLE : channel;
        String userAgent = userAgent(currentVersion);
        Outcome primary;
        Response latest = null;
        try {
            latest = fetcher.get(RELEASES_URL, userAgent);
            primary = evaluate(currentVersion, target, latest);
            if (target == Channel.STABLE
                    && (primary.kind() == Kind.UPDATE_AVAILABLE
                    || primary.kind() == Kind.UP_TO_DATE)) {
                // Stable is answered by /releases/latest: a pre-release is not a candidate, and
                // asking the list would only re-read the same final release.
                return primary;
            }
        } catch (IOException | RuntimeException ex) {
            primary = Outcome.unavailable(describe(ex));
        }

        if (target == Channel.EXPERIMENTAL) {
            // A pre-release never appears in /releases/latest, so the list has to be read even
            // when the stable answer looked fine: it may name a higher-numbered exp build.
            Outcome fromList = null;
            try {
                Response listResponse = fetcher.get(RELEASES_LIST_URL, userAgent);
                fromList = evaluateReleaseList(currentVersion, target, listResponse);
            } catch (IOException | RuntimeException ignored) {
                // Keep the stable answer as the fallback.
            }
            if (fromList != null) {
                if (fromList.kind() == Kind.UPDATE_AVAILABLE
                        && (primary.kind() != Kind.UPDATE_AVAILABLE
                        || compareRelease(fromList.version(), primary.version(), target) > 0)) {
                    return fromList;
                }
                if (fromList.kind() != Kind.UNAVAILABLE && primary.kind() == Kind.UNAVAILABLE) {
                    return fromList;
                }
            }
            if (primary.kind() != Kind.UNAVAILABLE) {
                return primary;
            }
        } else if (latest != null && latest.status() == 404) {
            // Stable: only a repository without a published final release needs the list, and it
            // is still filtered so a pre-release can never be offered.
            try {
                Response listResponse = fetcher.get(RELEASES_LIST_URL, userAgent);
                Outcome fromList = evaluateReleaseList(currentVersion, target, listResponse);
                if (fromList.kind() != Kind.UNAVAILABLE) {
                    return fromList;
                }
            } catch (IOException | RuntimeException ignored) {
                // Fall through to raw coop.version before giving up.
            }
        }

        // Fall back to coop.version on raw.githubusercontent.com (no REST API rate limit, works
        // behind CGNAT and before the first GitHub Release is tagged).
        try {
            Response versionFile = fetcher.get(MASTER_VERSION_URL, userAgent);
            Outcome fromFile = evaluateVersionFile(currentVersion, target, versionFile);
            if (fromFile.kind() != Kind.UNAVAILABLE) {
                return fromFile;
            }
        } catch (IOException | RuntimeException ignored) {
            // Keep the primary reason so the row reports the first concrete failure.
        }
        return primary;
    }

    static Outcome check(String currentVersion, String url, Fetcher fetcher) {
        return check(currentVersion, Channel.STABLE, url, fetcher);
    }

    static Outcome check(String currentVersion, Channel channel, String url, Fetcher fetcher) {
        Response response;
        try {
            response = fetcher.get(url, userAgent(currentVersion));
        } catch (IOException | RuntimeException ex) {
            return Outcome.unavailable(describe(ex));
        }
        return evaluate(currentVersion, channel, response);
    }

    private static String userAgent(String currentVersion) {
        String version = currentVersion == null || currentVersion.isBlank() ? "dev" : currentVersion.trim();
        return "starsector-coop-launcher/" + version;
    }

    /** The pure half: an HTTP answer in, a row's worth of conclusion out. */
    static Outcome evaluate(String currentVersion, Response response) {
        return evaluate(currentVersion, Channel.STABLE, response);
    }

    /** Channel-aware pure half: a non-candidate for the channel is not an answer to the question. */
    static Outcome evaluate(String currentVersion, Channel channel, Response response) {
        if (response == null) {
            return Outcome.unavailable("no answer");
        }
        if (response.status() == 404) {
            // The repository has no published release yet, which is the normal state before the
            // first one ships. Not a problem with anything.
            return Outcome.unavailable("no release published yet");
        }
        if (response.status() == 403 || response.status() == 429) {
            return Outcome.unavailable("GitHub rate limit");
        }
        if (response.status() != 200) {
            return Outcome.unavailable("HTTP " + response.status());
        }
        String tag;
        String htmlUrl;
        boolean prerelease;
        try {
            JSONObject json = new JSONObject(response.body());
            tag = json.optString("tag_name", "");
            htmlUrl = json.optString("html_url", "");
            prerelease = json.optBoolean("prerelease", false);
        } catch (Exception ex) {
            // org.json in starsector-core throws a checked JSONException, so this has to be broad.
            return Outcome.unavailable("unreadable answer");
        }
        if (normalise(tag).isEmpty()) {
            return Outcome.unavailable("no tag_name in the answer");
        }
        if (!isCandidate(tag, prerelease, channel)) {
            return Outcome.unavailable(channel == Channel.EXPERIMENTAL
                    ? "no experimental release" : "no stable release");
        }
        return compareOutcome(currentVersion, tag, htmlUrl, channel, prerelease);
    }

    /** Parses GitHub's {@code /releases} JSON array, picking the newest candidate release. */
    static Outcome evaluateReleaseList(String currentVersion, Response response) {
        return evaluateReleaseList(currentVersion, Channel.STABLE, response);
    }

    static Outcome evaluateReleaseList(String currentVersion, Channel channel, Response response) {
        if (response == null || response.status() != 200) {
            return Outcome.unavailable("no release published yet");
        }
        try {
            JSONArray array = new JSONArray(response.body());
            JSONObject best = selectBestRelease(array, channel);
            if (best == null) {
                return Outcome.unavailable(channel == Channel.EXPERIMENTAL
                        ? "no experimental release published yet" : "no release published yet");
            }
            String tag = best.optString("tag_name", "");
            String htmlUrl = best.optString("html_url", "");
            return compareOutcome(currentVersion, tag,
                    htmlUrl.isEmpty() ? RELEASES_PAGE_URL : htmlUrl, channel,
                    best.optBoolean("prerelease", false));
        } catch (Exception ex) {
            return Outcome.unavailable("unreadable answer");
        }
    }

    /**
     * Parses a LazyWizard/Version-Checker {@code coop.version} file from GitHub raw content
     * (whole-line and end-of-line {@code #} comments outside strings are stripped first).
     */
    static Outcome evaluateVersionFile(String currentVersion, Response response) {
        return evaluateVersionFile(currentVersion, Channel.STABLE, response);
    }

    static Outcome evaluateVersionFile(String currentVersion, Channel channel, Response response) {
        if (response == null || response.status() != 200) {
            return Outcome.unavailable("version file unavailable");
        }
        String stripped = stripHashComments(response.body());
        try {
            JSONObject json = new JSONObject(stripped);
            String remote = parseModVersion(json.opt("modVersion"));
            if (remote.isEmpty()) {
                return Outcome.unavailable("no modVersion in coop.version");
            }
            String downloadUrl = json.optString("directDownloadURL", "").trim();
            if (downloadUrl.isEmpty()) {
                downloadUrl = RELEASES_PAGE_URL;
            }
            return compareOutcome(currentVersion, remote, downloadUrl, channel, false);
        } catch (Exception ex) {
            return Outcome.unavailable("unreadable coop.version");
        }
    }

    private static Outcome compareOutcome(String currentVersion, String tagOrVersion, String url,
                                          Channel channel, boolean prerelease) {
        String released = displayVersion(tagOrVersion);
        if (released.isEmpty()) {
            return Outcome.unavailable("no tag_name in the answer");
        }
        boolean experimental = prerelease || isExperimentalTag(released);
        if (compareRelease(released, currentVersion, channel) > 0) {
            return new Outcome(Kind.UPDATE_AVAILABLE, released, url, "", experimental);
        }
        return new Outcome(Kind.UP_TO_DATE, released, url, "", experimental);
    }

    private static String parseModVersion(Object raw) {
        if (raw instanceof JSONObject obj) {
            if (!obj.has("major") && !obj.has("minor") && !obj.has("patch")) {
                return "";
            }
            int major = obj.optInt("major", 0);
            int minor = obj.optInt("minor", 0);
            int patch = obj.optInt("patch", 0);
            return major + "." + minor + "." + patch;
        }
        if (raw instanceof String text) {
            return text.trim();
        }
        return "";
    }

    /** Strips {@code #} comments from a {@code .version} file while preserving {@code #} inside strings. */
    static String stripHashComments(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length());
        boolean inString = false;
        boolean escaped = false;
        boolean inComment = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (inComment) {
                if (ch == '\n' || ch == '\r') {
                    inComment = false;
                    out.append(ch);
                }
                continue;
            }
            if (inString) {
                out.append(ch);
                if (escaped) {
                    escaped = false;
                } else if (ch == '\\') {
                    escaped = true;
                } else if (ch == '"') {
                    inString = false;
                }
                continue;
            }
            if (ch == '"') {
                inString = true;
                out.append(ch);
            } else if (ch == '#') {
                inComment = true;
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    /** The row for an outcome. Never {@link CoopInstallCheck.Status#FAIL}: this cannot block a launch. */
    public static CoopInstallCheck.Row row(Outcome outcome) {
        return row(outcome, "");
    }

    /**
     * The row for an outcome, optionally naming the installed version in its detail line.
     * Never {@link CoopInstallCheck.Status#FAIL}: this cannot block a launch.
     */
    public static CoopInstallCheck.Row row(Outcome outcome, String currentVersion) {
        String installed = normalise(currentVersion);
        return switch (outcome.kind()) {
            case UPDATE_AVAILABLE -> {
                String targetUrl = outcome.url().isEmpty() ? RELEASES_PAGE_URL : outcome.url();
                String channelNote = outcome.experimental() ? " (experimental)" : "";
                String prefix = installed.isEmpty()
                        ? ""
                        : "Installed " + installed + ", latest on GitHub is " + outcome.version() + ". ";
                String lead = outcome.experimental() ? "Experimental pre-release. " : "";
                yield new CoopInstallCheck.Row(
                        "Update available: " + outcome.version() + channelNote,
                        CoopInstallCheck.Status.WARN,
                        lead + prefix + "Both players must install the same release; open " + targetUrl,
                        "");
            }
            case UP_TO_DATE -> {
                String remote = normalise(outcome.version());
                String detail;
                if (installed.isEmpty()) {
                    detail = "GitHub has no newer release";
                } else if (compare(installed, remote) > 0) {
                    detail = "Local build " + installed + " is ahead of GitHub release " + outcome.version();
                } else {
                    detail = "Installed " + installed + " matches latest GitHub release ("
                            + outcome.version() + ")";
                }
                yield new CoopInstallCheck.Row(
                        "Up to date: " + outcome.version(),
                        CoopInstallCheck.Status.OK,
                        detail,
                        "");
            }
            case UNAVAILABLE -> new CoopInstallCheck.Row(
                    "Update check: unavailable (" + outcome.reason() + ")",
                    CoopInstallCheck.Status.INFO,
                    "This does not stop you launching. Check the release page by hand if you want"
                            + " to be sure you both have the same build.",
                    "");
        };
    }

    /**
     * A release is a candidate for a channel when it is not a draft and belongs to that line:
     * <ul>
     *   <li>stable: GitHub does not mark it {@code prerelease} and the tag is not {@code -exp.};</li>
     *   <li>experimental: any final release, plus a pre-release whose tag contains {@code -exp.}.
     *       A pre-release from another line ({@code -rc1}) is not this channel's business.</li>
     * </ul>
     */
    static boolean isCandidate(JSONObject release, Channel channel) {
        if (release == null) {
            return false;
        }
        return isCandidate(release.optString("tag_name", ""),
                release.optBoolean("prerelease", false), channel);
    }

    static boolean isCandidate(String tag, boolean prerelease, Channel channel) {
        if (normalise(tag).isEmpty()) {
            return false;
        }
        Channel target = channel == null ? Channel.STABLE : channel;
        boolean experimentalTag = isExperimentalTag(tag);
        if (target == Channel.EXPERIMENTAL) {
            return experimentalTag || !prerelease;
        }
        return !prerelease && !experimentalTag;
    }

    /** True when the tag names an experimental build cut from the experimental branch. */
    public static boolean isExperimentalTag(String tag) {
        String value = tag == null ? "" : tag.trim().toLowerCase(Locale.ROOT);
        return value.contains("-exp.") || value.endsWith("-exp");
    }

    /**
     * A tag as it should be shown and fed to {@link #compareRelease}: the leading {@code v} and
     * build metadata go, the {@code -exp.N} suffix stays. {@code v0.7.0-exp.4} becomes
     * {@code 0.7.0-exp.4}, {@code v0.7.0} becomes {@code 0.7.0}.
     */
    static String displayVersion(String tag) {
        String trimmed = tag == null ? "" : tag.trim();
        if (trimmed.startsWith("v") || trimmed.startsWith("V")) {
            trimmed = trimmed.substring(1);
        }
        int plus = trimmed.indexOf('+');
        if (plus >= 0) {
            trimmed = trimmed.substring(0, plus);
        }
        return trimmed.trim();
    }

    /** The {@code N} of an {@code -exp.N} suffix, or {@code -1} when the version has none. */
    static int experimentalSerial(String version) {
        String value = version == null ? "" : version.toLowerCase(Locale.ROOT);
        int marker = value.indexOf("-exp.");
        if (marker < 0) {
            return value.endsWith("-exp") ? 0 : -1;
        }
        int start = marker + "-exp.".length();
        int end = start;
        while (end < value.length() && Character.isDigit(value.charAt(end))) {
            end++;
        }
        if (end == start) {
            return -1;
        }
        try {
            return Integer.parseInt(value.substring(start, end));
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    /**
     * Compares a candidate release version with the installed version, honouring the channel.
     *
     * <p>The numeric {@code major.minor.patch} compare comes first, exactly as before. Only on the
     * experimental channel does the suffix break a tie: {@code -exp.5} is newer than
     * {@code -exp.4}, a final release of the same number is the promotion of that exp line and so
     * outranks any {@code -exp.N} of it, and an experimental tag never outranks a final release.
     * That is what keeps a stable install from being "updated" onto a pre-release.
     */
    static int compareRelease(String candidate, String current, Channel channel) {
        String cand = displayVersion(candidate);
        String cur = displayVersion(current);
        int base = compare(normalise(cand), normalise(cur));
        if (base != 0 || channel != Channel.EXPERIMENTAL) {
            return base;
        }
        int candExp = experimentalSerial(cand);
        int curExp = experimentalSerial(cur);
        if (candExp >= 0 && curExp >= 0) {
            return Integer.compare(candExp, curExp);
        }
        if (candExp >= 0) {
            return -1;
        }
        if (curExp >= 0) {
            return 1;
        }
        return 0;
    }

    /**
     * A tag as a version: a leading {@code v} goes, and so does everything from the first
     * {@code -}. {@code v1.2.0-rc1} and {@code 1.2.0} therefore compare equal, which is the safe
     * direction - a pre-release is not something to nag a player about.
     */
    static String normalise(String tag) {
        String trimmed = tag == null ? "" : tag.trim();
        if (trimmed.startsWith("v") || trimmed.startsWith("V")) {
            trimmed = trimmed.substring(1);
        }
        int dash = trimmed.indexOf('-');
        if (dash >= 0) {
            trimmed = trimmed.substring(0, dash);
        }
        int plus = trimmed.indexOf('+');
        if (plus >= 0) {
            trimmed = trimmed.substring(0, plus);
        }
        return trimmed.trim();
    }

    /**
     * Numeric {@code major.minor.patch} compare. Missing parts count as zero, so {@code 1.2} and
     * {@code 1.2.0} are equal, and a part that is not a number counts as zero rather than throwing -
     * a garbage tag has to produce "up to date", never a crash on a background thread.
     */
    static int compare(String left, String right) {
        String[] a = split(left);
        String[] b = split(right);
        int parts = Math.max(a.length, b.length);
        for (int i = 0; i < parts; i++) {
            int result = Integer.compare(part(a, i), part(b, i));
            if (result != 0) {
                return result;
            }
        }
        return 0;
    }

    private static String[] split(String version) {
        String value = version == null ? "" : version.trim();
        return value.isEmpty() ? new String[0] : value.split("\\.");
    }

    private static int part(String[] parts, int index) {
        if (index >= parts.length) {
            return 0;
        }
        try {
            return Integer.parseInt(parts[index].trim());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static Response fetch(String endpoint, String userAgent) throws IOException {
        URL url;
        try {
            url = URI.create(endpoint).toURL();
        } catch (RuntimeException ex) {
            throw new IOException("bad endpoint " + endpoint, ex);
        }
        if (!"https".equalsIgnoreCase(url.getProtocol())) {
            throw new IOException("refusing a non-HTTPS update endpoint: " + endpoint);
        }
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(TIMEOUT_MILLIS);
        connection.setReadTimeout(TIMEOUT_MILLIS);
        connection.setInstanceFollowRedirects(true);
        if ("api.github.com".equalsIgnoreCase(url.getHost())) {
            connection.setRequestProperty("Accept", "application/vnd.github+json");
        } else {
            connection.setRequestProperty("Accept", "application/json, text/plain");
        }
        connection.setRequestProperty("User-Agent", userAgent);
        try {
            int status = connection.getResponseCode();
            InputStream stream = status >= 400 ? connection.getErrorStream()
                    : connection.getInputStream();
            String body = "";
            if (stream != null) {
                try (InputStream open = stream) {
                    body = new String(open.readNBytes(MAX_RESPONSE_BYTES), StandardCharsets.UTF_8);
                }
            }
            return new Response(status, body);
        } finally {
            connection.disconnect();
        }
    }

    private static String describe(Throwable ex) {
        String message = ex.getMessage();
        if (message == null || message.isBlank()) {
            return ex.getClass().getSimpleName().toLowerCase(Locale.ROOT);
        }
        String trimmed = message.trim();
        return trimmed.length() > 80 ? trimmed.substring(0, 77) + "..." : trimmed;
    }
}
