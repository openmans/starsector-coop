package coop.net;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * Lightweight non-blocking NIO TCP pre-game lobby used on Starsector's green Title Screen
 * {@code CO-OP} modal so Host and Guest(s) can connect, see each other live, toggle Ready state,
 * receive the host's world settings, and synchronize launching into the campaign.
 *
 * <p>Deliberately uses only {@code java.nio.channels.*} and {@code java.net.*} (zero
 * {@code java.io.*}, zero background threads, zero reflection) so it stays 100% inside
 * Starsector's script sandbox and ticks cleanly on the main LWJGL frame thread.
 */
public final class CoopPreGameLobby {

    /** Last-resort cap when the settings cannot name one; real limit comes from coop.maxGuests. */
    private static final int MAX_CLIENTS = 3;
    private static final int MAX_LINE_BYTES = 256 * 1024;
    private static final int SAVE_CHUNK_BYTES = 48 * 1024;
    private static final int SAVE_CHUNKS_PER_TICK = 4;
    private static final long SAVE_TRANSFER_TIMEOUT_MS = 30_000L;
    /**
     * The pre-game lobby is the title-screen host's door, so it must not accept more people than the
     * co-op session can hold: it used to take eight while {@code coop.maxGuests} is 1..3, and the
     * extras then sat in a lobby that could never start them.
     */
    /** Tests drive the lobby with more guests than a real session holds; -1 means "ask the setting". */
    private int clientLimitOverride = -1;

    /**
     * The reason a guest receives when the lobby is already at {@code coop.maxGuests}. Sent on the
     * same {@code REJECT} line the password gate uses, so an old guest build still ends in
     * {@code ERROR} instead of hanging, and a current one can say why in words.
     */
    public static final String REJECT_LOBBY_FULL = "lobby_full";

    void forceClientLimitForTests(int limit) {
        clientLimitOverride = limit;
    }

    /** The guest slots this lobby currently allows; the UI shows it beside the start button. */
    public int clientCapacity() {
        return clientLimit();
    }

    int clientLimit() {
        if (clientLimitOverride > 0) {
            return clientLimitOverride;
        }
        try {
            String raw = coop.config.CoopOptionsStore.system()
                    .string(coop.config.CoopOptionsRegistry.MAX_GUESTS);
            int guests = Integer.parseInt(raw == null ? "" : raw.trim());
            return Math.max(1, Math.min(MAX_CLIENTS, guests));
        } catch (RuntimeException ex) {
            return 1;
        }
    }

    private static final long PING_INTERVAL_MS = 3_000L;
    private static final long PEER_TIMEOUT_MS = 12_000L;
    private static final long CONNECT_TIMEOUT_MS = 8_000L;

    public enum State {
        IDLE,
        HOSTING,
        CONNECTING,
        IN_LOBBY,
        TRANSFERRING_SAVE,
        LAUNCHING,
        ERROR
    }

    public record Member(String id, String name, boolean host, boolean ready) {
        public Member {
            id = id == null ? "" : id;
            name = name == null || name.isBlank() ? "Player" : name.trim();
        }
    }

    /** Per-player save package resolved by the host before starting a session. */
    public record SavePayload(String saveName, byte[] zipBytes, boolean ownSave) {
    }

    private static final class PeerLink {
        final String id;
        final SocketChannel channel;
        final StringBuilder rx = new StringBuilder();
        final ByteBuffer readBuf = ByteBuffer.allocate(4096);
        final List<ByteBuffer> txQueue = new ArrayList<>();
        String name = "";
        /** The guest's per-install id from its HELLO; may be empty on an older guest build. */
        String playerId = "";
        /** The guest's last character name (from its save index); empty when it has no saves. */
        String altName = "";
        boolean authed;
        boolean ready;
        long lastHeardAt;
        long closingAt;

        // Per-peer outbound save streaming
        byte[] outboundSaveZip;
        boolean outboundIsOwnSave;
        String outboundSaveName = "";
        int outboundTotalChunks;
        int outboundNextChunk;
        boolean outboundEndSent;
        boolean outboundSaveAcked;

        PeerLink(String id, SocketChannel channel, long now) {
            this.id = id;
            this.channel = channel;
            this.lastHeardAt = now;
        }
    }

    private State state = State.IDLE;
    private boolean hostMode;
    private ServerSocketChannel serverChannel;
    private int boundPort;
    private int nextClientSeq;

    // Host state
    private String hostPassword = "";
    private String localName = "Player";
    /** Guest side only: last character name from this install's save index (a second vault key). */
    private String localAltName = "";
    private boolean localReady;
    private String worldSeed = "";
    private String worldSize = "normal";
    private String worldAge = "mixed";
    private final List<PeerLink> clients = new ArrayList<>();
    /** Connections refused for lack of a slot, kept briefly so the REJECT is not lost to a RST. */
    private final List<PeerLink> refused = new ArrayList<>();

    // Guest state
    private PeerLink serverLink;
    private String guestPassword = "";
    private long connectStartedAt;
    private long nextPingAt;

    // Shared snapshot for UI
    private List<Member> members = List.of();
    private boolean launchTriggered;
    private boolean useSharedSaveOnStart;
    private String lastError = "";
    /** How many guest slots the host's lobby had when it refused this connection; 0 = not refused. */
    private int lastErrorLimit;
    private long revision;

    // Host save transfer timing
    private long saveTransferStartedAt;

    // Guest save transfer state
    private boolean receivingSave;
    private boolean incomingSaveIsOwn;
    private int expectedSaveChunks;
    private int receivedSaveChunks;
    private byte[][] incomingSaveChunks;
    private byte[] completedSaveZip;
    private boolean completedSaveIsOwn;

    public State state() { return state; }
    public boolean isActive() {
        return state == State.HOSTING
                || state == State.CONNECTING
                || state == State.IN_LOBBY
                || state == State.TRANSFERRING_SAVE;
    }
    public boolean isHost() { return hostMode; }
    public boolean isConnected() {
        return state == State.HOSTING || state == State.IN_LOBBY || state == State.TRANSFERRING_SAVE;
    }
    public boolean isTransferringSave() { return state == State.TRANSFERRING_SAVE || receivingSave; }
    public boolean isLaunchTriggered() { return launchTriggered; }
    public boolean useSharedSaveOnStart() { return useSharedSaveOnStart; }
    public boolean isLocalReady() { return localReady; }
    public int boundPort() { return boundPort; }
    public String worldSeed() { return worldSeed; }
    public String worldSize() { return worldSize; }
    public String worldAge() { return worldAge; }
    public String lastError() { return lastError; }
    /** Guest slots the refusing host had, when {@link #lastError()} is {@code LOBBY_FULL}; else 0. */
    public int lastErrorLimit() { return lastErrorLimit; }
    public long revision() { return revision; }
    public List<Member> members() { return members; }

    public int saveTransferPercent() {
        if (hostMode) {
            int total = 0;
            int sent = 0;
            for (PeerLink link : clients) {
                if (link.authed && link.outboundSaveZip != null) {
                    total += link.outboundTotalChunks;
                    sent += link.outboundNextChunk;
                }
            }
            if (total <= 0) return 0;
            return Math.min(100, Math.round((sent * 100f) / total));
        }
        if (expectedSaveChunks <= 0) return 0;
        return Math.min(100, Math.round((receivedSaveChunks * 100f) / expectedSaveChunks));
    }

    public byte[] consumeCompletedSaveZip() {
        byte[] out = completedSaveZip;
        completedSaveZip = null;
        return out;
    }

    public boolean consumeCompletedSaveIsOwn() {
        boolean own = completedSaveIsOwn;
        completedSaveIsOwn = false;
        return own;
    }

    public int totalCount() {
        return members.size();
    }

    public int readyCount() {
        int c = 0;
        for (Member m : members) {
            if (m.ready()) c++;
        }
        return c;
    }

    public boolean allReady() {
        return !members.isEmpty() && readyCount() == members.size();
    }

    /** Starts a non-blocking TCP lobby server on {@code port} (pass {@code 0} for an ephemeral test port). */
    public boolean startHost(int port, String password, String hostName,
                             String seed, String sectorSize, String sectorAge, long nowMillis) {
        stop();
        this.hostMode = true;
        this.hostPassword = password == null ? "" : password.trim();
        this.localName = sanitizeName(hostName, "Host");
        this.localReady = true;
        this.worldSeed = seed == null ? "" : seed.trim();
        this.worldSize = sectorSize == null || sectorSize.isBlank() ? "normal" : sectorSize.trim();
        this.worldAge = sectorAge == null || sectorAge.isBlank() ? "mixed" : sectorAge.trim();
        this.launchTriggered = false;
        this.lastError = "";
        this.lastErrorLimit = 0;

        try {
            ServerSocketChannel ssc = ServerSocketChannel.open();
            ssc.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            ssc.configureBlocking(false);
            ssc.bind(new InetSocketAddress(port));
            this.serverChannel = ssc;
            this.boundPort = ((InetSocketAddress) ssc.getLocalAddress()).getPort();
            this.state = State.HOSTING;
            this.nextPingAt = nowMillis + PING_INTERVAL_MS;
            rebuildHostMembers();
            bumpRevision();
            return true;
        } catch (Exception ex) {
            this.lastError = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            this.state = State.ERROR;
            bumpRevision();
            closeQuietly(serverChannel);
            serverChannel = null;
            return false;
        }
    }

    /** Updates world metadata while hosting and pushes the updated roster to all connected guests. */
    public void updateHostWorld(String seed, String sectorSize, String sectorAge) {
        if (!hostMode || state != State.HOSTING) {
            return;
        }
        String s = seed == null ? "" : seed.trim();
        String sz = sectorSize == null || sectorSize.isBlank() ? "normal" : sectorSize.trim();
        String ag = sectorAge == null || sectorAge.isBlank() ? "mixed" : sectorAge.trim();
        if (!s.equals(worldSeed) || !sz.equals(worldSize) || !ag.equals(worldAge)) {
            worldSeed = s;
            worldSize = sz;
            worldAge = ag;
            broadcastRoster();
            bumpRevision();
        }
    }

    /** Begins a non-blocking TCP connection to a host's pre-game lobby. */
    public boolean startGuest(String host, int port, String password, String guestName, long nowMillis) {
        stop();
        this.hostMode = false;
        this.guestPassword = password == null ? "" : password.trim();
        this.localName = sanitizeName(guestName, "Guest");
        this.localReady = false;
        this.launchTriggered = false;
        this.lastError = "";
        this.lastErrorLimit = 0;
        this.boundPort = port;
        this.members = List.of(new Member("local", this.localName, false, false));

        try {
            SocketChannel ch = SocketChannel.open();
            ch.configureBlocking(false);
            ch.setOption(StandardSocketOptions.TCP_NODELAY, true);
            boolean immediate = ch.connect(new InetSocketAddress(host, port));
            this.serverLink = new PeerLink("host", ch, nowMillis);
            this.connectStartedAt = nowMillis;
            this.nextPingAt = nowMillis + PING_INTERVAL_MS;
            this.state = State.CONNECTING;
            if (immediate) {
                sendGuestHello();
            }
            bumpRevision();
            return true;
        } catch (Exception ex) {
            this.lastError = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            this.state = State.ERROR;
            bumpRevision();
            return false;
        }
    }

    /** Toggles local Ready state and syncs it immediately across the lobby. */
    public void toggleLocalReady() {
        setLocalReady(!localReady);
    }

    public void setLocalReady(boolean ready) {
        if (!isActive() || this.localReady == ready) {
            return;
        }
        this.localReady = ready;
        if (hostMode) {
            rebuildHostMembers();
            broadcastRoster();
        } else if (serverLink != null && state == State.IN_LOBBY) {
            JSONObject msg = new JSONObject();
            putQuiet(msg, "t", "READY");
            putQuiet(msg, "ready", ready);
            enqueue(serverLink, msg);
        }
        bumpRevision();
    }

    /** Host triggers campaign launch: notifies all guests with final world settings and closes the lobby port. */
    public void triggerHostStart() {
        triggerHostStartInternal(false);
    }

    /**
     * Host triggers campaign launch while streaming a compressed save ZIP ({@code saveZipBytes})
     * to all connected guests first so every player loads the exact same shared save together.
     */
    public boolean triggerHostStartWithSave(String saveName, byte[] saveZipBytes, long nowMillis) {
        if (saveZipBytes == null || saveZipBytes.length == 0) {
            return triggerHostStartWithPlayerSaves(name -> null, nowMillis);
        }
        return triggerHostStartWithPlayerSaves(
                name -> new SavePayload(saveName, saveZipBytes, false), nowMillis);
    }

    /**
     * Host triggers campaign launch while streaming per-player save ZIPs resolved by lobby player name.
     * Guests with a stored personal save receive their own save ({@code ownSave=true}); guests without
     * one fall back to the host's save ({@code ownSave=false}).
     */
    public boolean triggerHostStartWithPlayerSaves(
            java.util.function.Function<String, SavePayload> saveResolver, long nowMillis) {
        return triggerHostStartWithPlayerSaves((name, playerId) -> saveResolver == null
                ? null : saveResolver.apply(name), nowMillis);
    }

    /**
     * Guest side: the character name its last save carries. Sent with HELLO as a second vault key —
     * a nickname typed on this screen must not hide a vault record stored under the name the guest
     *'s previous session announced.
     */
    public void setLocalAltName(String altName) {
        this.localAltName = altName == null ? "" : altName.trim();
    }

    /**
     * As above, with every name the host knows for the guest: the lobby name, the character name from
     * the guest's save index, and its per-install id. The vault resolver tries all of them (and their
     * sanitized forms); the first unique match wins, and an ambiguous match is refused.
     */
    public boolean triggerHostStartWithGuestIdentities(
            java.util.function.Function<GuestIdentity, SavePayload> saveResolver, long nowMillis) {
        return transferSaves(link -> saveResolver == null ? null
                : saveResolver.apply(new GuestIdentity(link.name, link.altName, link.playerId)), nowMillis);
    }

    /** What the host knows about one guest at launch: lobby name, character name, install id. */
    public record GuestIdentity(String name, String altName, String playerId) {
        public GuestIdentity {
            name = name == null ? "" : name.trim();
            altName = altName == null ? "" : altName.trim();
            playerId = playerId == null ? "" : playerId.trim();
        }
    }

    /**
     * As above, but the resolver also receives the guest's per-install player id from its HELLO.
     * The id is what makes the Player Vault lookup survive a nickname change: the vault is keyed by
     * both the display name and the id, and a guest that renamed itself still matches its own save.
     */
    public boolean triggerHostStartWithPlayerSaves(
            java.util.function.BiFunction<String, String, SavePayload> saveResolver, long nowMillis) {
        return transferSaves(link -> saveResolver == null ? null
                : saveResolver.apply(link.name, link.playerId), nowMillis);
    }

    /** The one transfer loop: resolve a payload per authenticated guest, then stream it. */
    private boolean transferSaves(java.util.function.Function<PeerLink, SavePayload> saveResolver,
                                  long nowMillis) {
        if (!hostMode || state != State.HOSTING) {
            return false;
        }
        resetTransferState();
        int transferringCount = 0;
        for (PeerLink link : clients) {
            if (!link.authed) {
                continue;
            }
            SavePayload payload = saveResolver == null ? null : saveResolver.apply(link);
            if (payload != null && payload.zipBytes() != null && payload.zipBytes().length > 0) {
                byte[] zip = payload.zipBytes();
                String sName = (payload.saveName() == null || payload.saveName().isBlank())
                        ? "save_coop_shared" : payload.saveName();
                link.outboundSaveZip = zip;
                link.outboundIsOwnSave = payload.ownSave();
                link.outboundSaveName = sName;
                link.outboundTotalChunks = (zip.length + SAVE_CHUNK_BYTES - 1) / SAVE_CHUNK_BYTES;
                link.outboundNextChunk = 0;
                link.outboundEndSent = false;
                link.outboundSaveAcked = false;

                JSONObject begin = new JSONObject();
                putQuiet(begin, "t", "SAVE_BEGIN");
                putQuiet(begin, "name", sName);
                putQuiet(begin, "size", zip.length);
                putQuiet(begin, "chunks", link.outboundTotalChunks);
                putQuiet(begin, "ownSave", payload.ownSave());
                enqueue(link, begin);
                flush(link);
                transferringCount++;
            } else {
                link.outboundSaveAcked = true;
            }
        }
        if (transferringCount == 0) {
            triggerHostStartInternal(false);
            return false;
        }
        this.saveTransferStartedAt = nowMillis;
        this.useSharedSaveOnStart = true;
        this.state = State.TRANSFERRING_SAVE;
        bumpRevision();
        return true;
    }

    private void triggerHostStartInternal(boolean sharedSave) {
        if (!hostMode || (state != State.HOSTING && state != State.TRANSFERRING_SAVE)) {
            return;
        }
        this.useSharedSaveOnStart = sharedSave;
        JSONObject start = new JSONObject();
        putQuiet(start, "t", "START");
        putQuiet(start, "useSharedSave", sharedSave);
        putQuiet(start, "seed", worldSeed);
        putQuiet(start, "size", worldSize);
        putQuiet(start, "age", worldAge);
        putQuiet(start, "port", boundPort);
        for (PeerLink link : clients) {
            if (link.authed) {
                enqueue(link, start);
                flush(link);
            }
        }
        resetTransferState();
        launchTriggered = true;
        state = State.LAUNCHING;
        closeChannelsOnly();
        bumpRevision();
    }

    /** Advances non-blocking I/O; call once per UI frame. Returns {@code true} if state/roster changed. */
    public boolean tick(long nowMillis) {
        long before = revision;
        if (hostMode && (state == State.HOSTING || state == State.TRANSFERRING_SAVE)) {
            tickHost(nowMillis);
        } else if (!hostMode && (state == State.CONNECTING || state == State.IN_LOBBY
                || state == State.TRANSFERRING_SAVE)) {
            tickGuest(nowMillis);
        }
        return revision != before;
    }

    /** Closes all sockets and resets lobby state to {@link State#IDLE}. */
    public void stop() {
        closeChannelsOnly();
        resetTransferState();
        state = State.IDLE;
        hostMode = false;
        boundPort = 0;
        localReady = false;
        launchTriggered = false;
        useSharedSaveOnStart = false;
        lastError = "";
        members = List.of();
        bumpRevision();
    }

    /** Closes sockets while preserving {@link #launchTriggered} and world settings for transition into campaign. */
    public void closeChannelsKeepSummary() {
        closeChannelsOnly();
        if (state == State.HOSTING || state == State.CONNECTING
                || state == State.IN_LOBBY || state == State.TRANSFERRING_SAVE) {
            state = State.IDLE;
            bumpRevision();
        }
    }

    private void resetTransferState() {
        for (PeerLink link : clients) {
            link.outboundSaveZip = null;
            link.outboundIsOwnSave = false;
            link.outboundSaveName = "";
            link.outboundTotalChunks = 0;
            link.outboundNextChunk = 0;
            link.outboundEndSent = false;
            link.outboundSaveAcked = false;
        }
        saveTransferStartedAt = 0L;
        receivingSave = false;
        incomingSaveIsOwn = false;
        expectedSaveChunks = 0;
        receivedSaveChunks = 0;
        incomingSaveChunks = null;
        completedSaveZip = null;
        completedSaveIsOwn = false;
    }

    // ---- Host NIO loop ----

    private void tickHost(long now) {
        if (serverChannel != null) {
            try {
                while (true) {
                    SocketChannel accepted = serverChannel.accept();
                    if (accepted == null) {
                        break;
                    }
                    if (clients.size() >= clientLimit()) {
                        rejectLobbyFull(accepted, now);
                        continue;
                    }
                    accepted.configureBlocking(false);
                    accepted.setOption(StandardSocketOptions.TCP_NODELAY, true);
                    String id = "g" + (++nextClientSeq);
                    clients.add(new PeerLink(id, accepted, now));
                }
            } catch (Exception ex) {
                this.lastError = "Accept error: " + ex.getMessage();
                bumpRevision();
            }
        }

        boolean changed = false;
        tickRefused(now);
        boolean sendPing = now >= nextPingAt;
        if (sendPing) {
            nextPingAt = now + PING_INTERVAL_MS;
        }

        Iterator<PeerLink> it = clients.iterator();
        while (it.hasNext()) {
            PeerLink link = it.next();
            if (link.closingAt > 0L) {
                flush(link);
                if (now >= link.closingAt) {
                    closeQuietly(link.channel);
                    it.remove();
                }
                continue;
            }
            boolean alive = readAndProcessHost(link, now);
            if (link.closingAt > 0L) {
                flush(link);
                continue;
            }
            if (alive && now - link.lastHeardAt > PEER_TIMEOUT_MS) {
                alive = false;
            }
            if (alive && sendPing && link.authed) {
                JSONObject ping = new JSONObject();
                putQuiet(ping, "t", "PING");
                enqueue(link, ping);
            }
            if (alive && !flush(link)) {
                alive = false;
            }
            if (!alive) {
                boolean wasAuthed = link.authed;
                closeQuietly(link.channel);
                it.remove();
                if (wasAuthed) {
                    changed = true;
                }
            }
        }

        if (changed) {
            rebuildHostMembers();
            broadcastRoster();
            bumpRevision();
        }

        if (state == State.TRANSFERRING_SAVE) {
            int authedCount = 0;
            int ackedCount = 0;
            for (PeerLink link : clients) {
                if (!link.authed) {
                    continue;
                }
                authedCount++;
                if (link.outboundSaveZip != null) {
                    int sentThisTick = 0;
                    while (link.outboundNextChunk < link.outboundTotalChunks && sentThisTick < SAVE_CHUNKS_PER_TICK) {
                        int idx = link.outboundNextChunk++;
                        int startOff = idx * SAVE_CHUNK_BYTES;
                        int len = Math.min(SAVE_CHUNK_BYTES, link.outboundSaveZip.length - startOff);
                        byte[] slice = new byte[len];
                        System.arraycopy(link.outboundSaveZip, startOff, slice, 0, len);
                        JSONObject chunkMsg = new JSONObject();
                        putQuiet(chunkMsg, "t", "SAVE_CHUNK");
                        putQuiet(chunkMsg, "i", idx);
                        putQuiet(chunkMsg, "d", Base64.getEncoder().encodeToString(slice));
                        enqueue(link, chunkMsg);
                        sentThisTick++;
                        bumpRevision();
                    }
                    if (link.outboundNextChunk >= link.outboundTotalChunks && !link.outboundEndSent) {
                        link.outboundEndSent = true;
                        JSONObject endMsg = new JSONObject();
                        putQuiet(endMsg, "t", "SAVE_END");
                        enqueue(link, endMsg);
                        bumpRevision();
                    }
                }
                flush(link);
                if (link.outboundSaveAcked) {
                    ackedCount++;
                }
            }
            if ((authedCount == 0 || ackedCount >= authedCount)
                    || (saveTransferStartedAt > 0L && now - saveTransferStartedAt > SAVE_TRANSFER_TIMEOUT_MS)) {
                triggerHostStartInternal(true);
            }
        }
    }

    /**
     * Refuses one freshly accepted connection because every slot {@code coop.maxGuests} allows is
     * taken, and says so on the wire before closing. The old behaviour closed the socket with no
     * byte: the guest sat in {@code CONNECTING} until its eight-second connect timeout and then
     * reported "Host closed the lobby", which reads like a crash rather than a full room.
     *
     * <p>The refusal is not written-and-closed in one go. The guest has already sent its
     * {@code HELLO}, and closing a socket with unread data queued makes Windows answer with RST,
     * which can throw away the REJECT that was just written - the guest then sees exactly the
     * "Host closed the lobby" this is meant to replace. So the connection is kept in
     * {@link #refused} for the same 300 ms grace the password gate gives its own REJECT, with every
     * tick draining the inbound bytes it will never read and re-flushing the line.
     */
    private void rejectLobbyFull(SocketChannel accepted, long now) {
        PeerLink link = new PeerLink("refused", accepted, now);
        try {
            accepted.configureBlocking(false);
            accepted.setOption(StandardSocketOptions.TCP_NODELAY, true);
            JSONObject rej = new JSONObject();
            putQuiet(rej, "t", "REJECT");
            putQuiet(rej, "reason", REJECT_LOBBY_FULL);
            putQuiet(rej, "limit", clientLimit());
            enqueue(link, rej);
            flush(link);
            link.closingAt = now + 300L;
            refused.add(link);
        } catch (Exception ignored) {
            closeQuietly(accepted);
        }
    }

    /** Drains and closes the connections from {@link #rejectLobbyFull}. */
    private void tickRefused(long now) {
        if (refused.isEmpty()) {
            return;
        }
        Iterator<PeerLink> it = refused.iterator();
        while (it.hasNext()) {
            PeerLink link = it.next();
            // Read whatever the guest sent (its HELLO) so the eventual close is not a RST, then
            // make sure the refusal is on the wire.
            readLines(link, now);
            flush(link);
            if (now >= link.closingAt) {
                closeQuietly(link.channel);
                it.remove();
            }
        }
    }

    private boolean readAndProcessHost(PeerLink link, long now) {
        List<String> lines = readLines(link, now);
        if (lines == null) {
            return false;
        }
        for (String line : lines) {
            try {
                JSONObject msg = new JSONObject(line);
                String type = msg.optString("t", "");
                switch (type) {
                    case "HELLO" -> {
                        String pw = msg.optString("pw", "").trim();
                        if (!hostPassword.isEmpty() && !hostPassword.equals(pw)) {
                            JSONObject rej = new JSONObject();
                            putQuiet(rej, "t", "REJECT");
                            putQuiet(rej, "reason", "wrong_password");
                            enqueue(link, rej);
                            flush(link);
                            // Keep socket open briefly so Windows TCP delivers REJECT before FIN
                            link.closingAt = now + 300L;
                            return true;
                        }
                        link.name = sanitizeName(msg.optString("name", ""), "Guest " + link.id);
                        link.playerId = msg.optString("pid", "").trim();
                        link.altName = msg.optString("altName", "").trim();
                        link.authed = true;
                        link.ready = false;
                        rebuildHostMembers();
                        broadcastRoster();
                        bumpRevision();
                    }
                    case "READY" -> {
                        if (link.authed) {
                            boolean r = msg.optBoolean("ready", false);
                            if (link.ready != r) {
                                link.ready = r;
                                rebuildHostMembers();
                                broadcastRoster();
                                bumpRevision();
                            }
                        }
                    }
                    case "LEAVE" -> {
                        return false;
                    }
                    case "SAVE_ACK" -> {
                        if (link.authed && state == State.TRANSFERRING_SAVE) {
                            link.outboundSaveAcked = true;
                            bumpRevision();
                        }
                    }
                    case "PING" -> {
                        JSONObject pong = new JSONObject();
                        putQuiet(pong, "t", "PONG");
                        enqueue(link, pong);
                    }
                    default -> {
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return true;
    }

    private void rebuildHostMembers() {
        List<Member> list = new ArrayList<>(1 + clients.size());
        list.add(new Member("host", localName, true, localReady));
        for (PeerLink link : clients) {
            if (link.authed) {
                list.add(new Member(link.id, link.name, false, link.ready));
            }
        }
        this.members = List.copyOf(list);
    }

    private void broadcastRoster() {
        JSONObject msg = new JSONObject();
        putQuiet(msg, "t", "ROSTER");
        putQuiet(msg, "seed", worldSeed);
        putQuiet(msg, "size", worldSize);
        putQuiet(msg, "age", worldAge);
        putQuiet(msg, "port", boundPort);
        JSONArray arr = new JSONArray();
        for (Member m : members) {
            JSONObject item = new JSONObject();
            putQuiet(item, "id", m.id());
            putQuiet(item, "name", m.name());
            putQuiet(item, "host", m.host());
            putQuiet(item, "ready", m.ready());
            arr.put(item);
        }
        putQuiet(msg, "members", arr);
        for (PeerLink link : clients) {
            if (link.authed) {
                enqueue(link, msg);
                flush(link);
            }
        }
    }

    // ---- Guest NIO loop ----

    private void tickGuest(long now) {
        if (serverLink == null) {
            state = State.ERROR;
            lastError = "Disconnected";
            bumpRevision();
            return;
        }
        if (state == State.CONNECTING) {
            try {
                if (!serverLink.channel.isConnected()) {
                    if (!serverLink.channel.finishConnect()) {
                        if (now - connectStartedAt > CONNECT_TIMEOUT_MS) {
                            failGuest("Connection timed out");
                        }
                        // CRITICAL: never call write/read on a SocketChannel before finishConnect() returns true!
                        return;
                    }
                    sendGuestHello();
                    serverLink.lastHeardAt = now;
                    connectStartedAt = now;
                }
            } catch (Exception ex) {
                failGuest(ex.getMessage() == null ? "Could not reach host" : ex.getMessage());
                return;
            }
        }

        if (now >= nextPingAt && (state == State.IN_LOBBY || state == State.TRANSFERRING_SAVE)) {
            nextPingAt = now + PING_INTERVAL_MS;
            JSONObject ping = new JSONObject();
            putQuiet(ping, "t", "PING");
            enqueue(serverLink, ping);
        }

        if (!flush(serverLink)) {
            failGuest("Lost connection to host lobby");
            return;
        }

        List<String> lines = readLines(serverLink, now);
        if (lines == null) {
            if (!launchTriggered) {
                failGuest("Host closed the lobby");
            }
            return;
        }
        for (String line : lines) {
            handleGuestMessage(line);
            if (state != State.CONNECTING && state != State.IN_LOBBY && state != State.TRANSFERRING_SAVE) {
                return;
            }
        }
        if ((state == State.IN_LOBBY || state == State.TRANSFERRING_SAVE)
                && now - serverLink.lastHeardAt > PEER_TIMEOUT_MS) {
            failGuest("Host lobby timed out");
        }
    }

    private void sendGuestHello() {
        if (serverLink == null || serverLink.authed) {
            return;
        }
        serverLink.authed = true;
        JSONObject hello = new JSONObject();
        putQuiet(hello, "t", "HELLO");
        putQuiet(hello, "name", localName);
        // The per-install id is stable across nicknames: the host keeps the vault keyed by it too,
        // so a guest who renames itself still gets its own save instead of the host's.
        putQuiet(hello, "pid", coop.session.CoopPlayerIdentity.readStored());
        // The character name the guest's last save carries: a different nickname on this screen must
        // not hide a vault record stored under the character name the previous session announced.
        putQuiet(hello, "altName", localAltName);
        putQuiet(hello, "pw", guestPassword);
        enqueue(serverLink, hello);
        flush(serverLink);
    }

    private void handleGuestMessage(String line) {
        try {
            JSONObject msg = new JSONObject(line);
            String type = msg.optString("t", "");
            switch (type) {
                case "ROSTER" -> {
                    state = State.IN_LOBBY;
                    worldSeed = msg.optString("seed", worldSeed).trim();
                    String sz = msg.optString("size", "").trim();
                    if (!sz.isEmpty()) worldSize = sz;
                    String ag = msg.optString("age", "").trim();
                    if (!ag.isEmpty()) worldAge = ag;
                    int p = msg.optInt("port", boundPort);
                    if (p > 0) boundPort = p;

                    List<Member> parsed = new ArrayList<>();
                    JSONArray arr = msg.optJSONArray("members");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject item = arr.optJSONObject(i);
                            if (item != null) {
                                parsed.add(new Member(
                                        item.optString("id", ""),
                                        item.optString("name", "Player"),
                                        item.optBoolean("host", false),
                                        item.optBoolean("ready", false)));
                            }
                        }
                    }
                    if (!parsed.equals(this.members)) {
                        this.members = List.copyOf(parsed);
                    }
                    bumpRevision();
                }
                case "SAVE_BEGIN" -> {
                    int total = Math.max(0, msg.optInt("chunks", 0));
                    if (total > 0) {
                        receivingSave = true;
                        incomingSaveIsOwn = msg.optBoolean("ownSave", false);
                        state = State.TRANSFERRING_SAVE;
                        expectedSaveChunks = total;
                        receivedSaveChunks = 0;
                        incomingSaveChunks = new byte[total][];
                        completedSaveZip = null;
                        completedSaveIsOwn = false;
                        bumpRevision();
                    }
                }
                case "SAVE_CHUNK" -> {
                    int idx = msg.optInt("i", -1);
                    String b64 = msg.optString("d", "");
                    if (receivingSave && incomingSaveChunks != null
                            && idx >= 0 && idx < expectedSaveChunks && !b64.isEmpty()) {
                        if (incomingSaveChunks[idx] == null) {
                            incomingSaveChunks[idx] = Base64.getDecoder().decode(b64);
                            receivedSaveChunks++;
                            bumpRevision();
                        }
                    }
                }
                case "SAVE_END" -> {
                    if (receivingSave && incomingSaveChunks != null) {
                        int totalLen = 0;
                        boolean complete = true;
                        for (byte[] ch : incomingSaveChunks) {
                            if (ch == null) {
                                complete = false;
                                break;
                            }
                            totalLen += ch.length;
                        }
                        if (complete && totalLen > 0) {
                            byte[] assembled = new byte[totalLen];
                            int pos = 0;
                            for (byte[] ch : incomingSaveChunks) {
                                System.arraycopy(ch, 0, assembled, pos, ch.length);
                                pos += ch.length;
                            }
                            completedSaveZip = assembled;
                            completedSaveIsOwn = incomingSaveIsOwn;
                        }
                        receivingSave = false;
                        incomingSaveChunks = null;
                        JSONObject ack = new JSONObject();
                        putQuiet(ack, "t", "SAVE_ACK");
                        enqueue(serverLink, ack);
                        flush(serverLink);
                        bumpRevision();
                    }
                }
                case "START" -> {
                    String s = msg.optString("seed", "").trim();
                    if (!s.isEmpty()) worldSeed = s;
                    String sz = msg.optString("size", "").trim();
                    if (!sz.isEmpty()) worldSize = sz;
                    String ag = msg.optString("age", "").trim();
                    if (!ag.isEmpty()) worldAge = ag;
                    int p = msg.optInt("port", boundPort);
                    if (p > 0) boundPort = p;
                    useSharedSaveOnStart = msg.optBoolean("useSharedSave", false);
                    receivingSave = false;
                    launchTriggered = true;
                    state = State.LAUNCHING;
                    closeChannelsOnly();
                    bumpRevision();
                }
                case "REJECT" -> {
                    String reason = msg.optString("reason", "rejected");
                    if (REJECT_LOBBY_FULL.equals(reason)) {
                        lastErrorLimit = msg.optInt("limit", 0);
                        failGuest("LOBBY_FULL");
                    } else {
                        failGuest("wrong_password".equals(reason) ? "WRONG_PASSWORD" : reason);
                    }
                }
                case "PING" -> {
                    JSONObject pong = new JSONObject();
                    putQuiet(pong, "t", "PONG");
                    enqueue(serverLink, pong);
                    flush(serverLink);
                }
                default -> {
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void failGuest(String error) {
        closeChannelsOnly();
        this.lastError = error == null ? "Connection failed" : error;
        this.state = State.ERROR;
        bumpRevision();
    }

    // ---- Framing helpers (zero java.io.*) ----

    private static List<String> readLines(PeerLink link, long now) {
        List<String> out = new ArrayList<>();
        try {
            while (true) {
                link.readBuf.clear();
                int n = link.channel.read(link.readBuf);
                if (n < 0) {
                    return out.isEmpty() ? null : out;
                }
                if (n == 0) {
                    break;
                }
                link.lastHeardAt = now;
                link.readBuf.flip();
                byte[] bytes = new byte[link.readBuf.remaining()];
                link.readBuf.get(bytes);
                link.rx.append(new String(bytes, StandardCharsets.UTF_8));
                if (link.rx.length() > MAX_LINE_BYTES * 4) {
                    return null;
                }
                int nl;
                while ((nl = link.rx.indexOf("\n")) >= 0) {
                    String line = link.rx.substring(0, nl).trim();
                    link.rx.delete(0, nl + 1);
                    if (!line.isEmpty()) {
                        out.add(line);
                    }
                }
            }
            return out;
        } catch (Exception ex) {
            return out.isEmpty() ? null : out;
        }
    }

    private static void enqueue(PeerLink link, JSONObject msg) {
        if (link == null) return;
        byte[] data = (msg.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        link.txQueue.add(ByteBuffer.wrap(data));
    }

    private static boolean flush(PeerLink link) {
        if (link == null) return false;
        try {
            while (!link.txQueue.isEmpty()) {
                ByteBuffer buf = link.txQueue.get(0);
                link.channel.write(buf);
                if (buf.hasRemaining()) {
                    break;
                }
                link.txQueue.remove(0);
            }
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    private void closeChannelsOnly() {
        if (!hostMode && serverLink != null && state == State.IN_LOBBY && !launchTriggered) {
            JSONObject leave = new JSONObject();
            putQuiet(leave, "t", "LEAVE");
            enqueue(serverLink, leave);
            flush(serverLink);
        }
        closeQuietly(serverChannel);
        serverChannel = null;
        for (PeerLink link : clients) {
            closeQuietly(link.channel);
        }
        clients.clear();
        for (PeerLink link : refused) {
            closeQuietly(link.channel);
        }
        refused.clear();
        if (serverLink != null) {
            closeQuietly(serverLink.channel);
            serverLink = null;
        }
    }

    private static void closeQuietly(java.nio.channels.Channel ch) {
        if (ch != null) {
            try {
                ch.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static void putQuiet(JSONObject obj, String key, Object val) {
        try {
            obj.put(key, val);
        } catch (Exception ignored) {
        }
    }

    private static String sanitizeName(String raw, String fallback) {
        if (raw == null) {
            return fallback;
        }
        String clean = raw.replace('\n', ' ').replace('\r', ' ').trim();
        if (clean.isEmpty()) {
            return fallback;
        }
        return clean.length() > 28 ? clean.substring(0, 28) : clean;
    }

    private void bumpRevision() {
        revision++;
    }
}
