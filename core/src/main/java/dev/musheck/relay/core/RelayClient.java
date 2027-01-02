package dev.musheck.relay.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A connection to a 2B2T Relay: Mojang login, key pinning, end-to-end encryption.
 * All methods are thread-safe; callbacks arrive on the client's own threads.
 */
public final class RelayClient {
    static final Gson GSON = new GsonBuilder().disableHtmlEscaping()
            .registerTypeAdapter(Pins.Device.class, Pins.DEVICE_JSON).create();
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    /**
     * Messages are for the moment: one that took longer than this to arrive is discarded, so a
     * device that comes back after a while is not flooded and a bot does not act on old commands.
     */
    public static final long MAX_AGE_MS = 15L * 60_000L;
    private static final long MAX_FUTURE_MS = 5L * 60_000L;
    private static final int WATCH_MAX = 200;
    /** How often to ask Mojang for its signing keys again while they are unavailable. */
    private static final long MOJANG_RETRY_MS = 30_000;
    /** How often messages that could not be checked yet are tried again. */
    private static final long DEFERRED_RETRY_MS = 20_000;
    private static final int DEFERRED_MAX = 2000;

    /** The player's Minecraft session, provided by the game or the proxy. */
    public interface Session {
        UUID uuid();

        String name();

        /** Mojang's session "join" with this server id (as when joining a Minecraft server). */
        void joinServer(String serverId) throws Exception;

        /** The Mojang player certificate (profile key), if available; makes this device verified. */
        Optional<MojangKeys.PlayerCertificate> certificate();
    }

    public interface Listener {
        void onMessage(Incoming message);

        default void onPresence(UUID uuid, boolean online) {}

        /** Background information, for the log. */
        default void onNotice(String text) {}

        /**
         * Something the user should see: a blocked or dropped message, a new or unverified device,
         * a name that changed hands, state that could not be saved.
         */
        default void onWarning(String text) {
            onNotice(text);
        }

        /** A message from {@code from} was not shown because its device is not trusted. */
        default void onBlocked(UUID from, String text) {
            onWarning(text);
        }

        default void onDisconnected(String reason) {}
    }

    public record Incoming(String id, UUID from, String fromName, UUID to, String text, long sentMs, boolean fromSelf, String warning) {}

    public record SendResult(String id, int online, int devices, List<String> notes) {}

    /**
     * @param devices every valid device the relay lists, used or not
     * @param notes things to tell the user that were not shown in this session yet
     */
    public record Peer(UUID uuid, String name, List<Pins.Decision> devices, List<Bundle> bundles, List<String> notes) {}

    public static final class Config {
        public String relayUrl = "wss://relay.musheck.dev/ws";
        public String sessionUrl = "https://sessionserver.mojang.com";
        public String servicesUrl = "https://api.minecraftservices.com";
        /** Per-account directory for device.json, pins.json and seen.json. */
        public Path stateDir;
    }

    /** The relay refused a request. */
    public static final class RelayException extends RuntimeException {
        public final String code;

        public RelayException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** A message that arrived more than {@link #MAX_AGE_MS} after it was sent. */
    private static final class Expired extends RuntimeException {
        final UUID from;
        final String name;

        Expired(UUID from, String name) {
            super("message expired");
            this.from = from;
            this.name = name;
        }
    }

    private static final class Blocked extends RuntimeException {
        final UUID from;
        final String device;

        Blocked(UUID from, String device, String message) {
            super(message);
            this.from = from;
            this.device = device;
        }
    }

    /** A temporary problem (network, timeout); retrying later may work. */
    public static final class TransientException extends RuntimeException {
        public TransientException(String message) {
            super(message);
        }
    }

    private final Config config;
    private final Session session;
    private final Listener listener;
    private final HttpClient http;
    private final DeviceKeys keys;
    private final Pins pins;
    private final SeenCache seen;
    private final ExecutorService sendExec = Executors.newSingleThreadExecutor(daemon("relay-send"));
    private final ScheduledExecutorService procExec = Executors.newSingleThreadScheduledExecutor(daemon("relay-incoming"));
    /** Messages that could not be checked yet (temporary problem); only touched on procExec. */
    private final ArrayDeque<JsonObject> deferred = new ArrayDeque<>();
    private boolean retryScheduled;
    /** Sender devices whose blocked messages were already reported in this session. */
    private final java.util.Set<String> blockedReported = ConcurrentHashMap.newKeySet();
    private final java.util.Set<UUID> expiredReported = ConcurrentHashMap.newKeySet();
    /** Tests only: shifts the time written into sent messages, to produce old ones. */
    volatile long sendClockOffsetMs;
    private final Object saveLock = new Object();
    private String pinsSaved = "";
    private long mojangTriedMs;
    private final Map<String, CompletableFuture<JsonObject>> pending = new ConcurrentHashMap<>();
    private final AtomicLong nextRid = new AtomicLong(1);
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Map<UUID, Boolean> presence = new ConcurrentHashMap<>();
    private final LinkedHashMap<UUID, Boolean> watched = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<UUID, List<CompletableFuture<Boolean>>> presenceWaiters = new HashMap<>();
    private volatile WebSocket ws;
    private volatile MojangKeys mojangKeys = MojangKeys.empty();
    private volatile boolean verified;

    private RelayClient(Config config, Session session, Listener listener, DeviceKeys keys, Pins pins, SeenCache seen) {
        this.config = config;
        this.session = session;
        this.listener = listener;
        this.keys = keys;
        this.pins = pins;
        this.seen = seen;
        this.http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    // ---- connecting ---------------------------------------------------------------------------

    /** Connects and logs in. Completes exceptionally with RelayException or TransientException. */
    public static CompletableFuture<RelayClient> connect(Config config, Session session, Listener listener) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                Files.createDirectories(config.stateDir);
                Path keyFile = config.stateDir.resolve("device.json");
                boolean newDevice = !Files.exists(keyFile);
                DeviceKeys keys = loadOrCreateKeys(keyFile);
                List<String> problems = new ArrayList<>();
                Pins pins = loadPins(config.stateDir.resolve("pins.json"), problems);
                SeenCache seen = loadSeen(config.stateDir.resolve("seen.json"), newDevice, problems);
                RelayClient c = new RelayClient(config, session, listener, keys, pins, seen);
                problems.forEach(listener::onWarning);
                c.noteName(session.name(), session.uuid());
                c.pins.pinOwn(session.uuid(), keys.device, keys.ikSig());
                c.savePins();
                c.login();
                return c;
            } catch (IOException e) {
                throw new TransientException("could not reach the relay: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TransientException("interrupted");
            }
        });
    }

    public static String host(String relayUrl) {
        URI uri = URI.create(relayUrl);
        if (!"wss".equals(uri.getScheme()) && !"ws".equals(uri.getScheme())) {
            throw new IllegalArgumentException("relay URL must start with wss://");
        }
        if (uri.getRawUserInfo() != null || uri.getHost() == null) {
            throw new IllegalArgumentException("relay URL must be wss://host[:port]/path");
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        // Without TLS anyone on the network path is "the relay". Only for local testing.
        if ("ws".equals(uri.getScheme()) && !host.equals("localhost") && !host.equals("127.0.0.1") && !host.equals("[::1]")) {
            throw new IllegalArgumentException("ws:// (no encryption) is only allowed for localhost; use wss://");
        }
        return host;
    }

    private void login() throws IOException, InterruptedException {
        String host = host(config.relayUrl);
        try {
            mojangKeys();
        } catch (TransientException e) {
            listener.onNotice(e.getMessage() + "; messages wait until they are available");
        }
        MojangKeys.PlayerCertificate cert = session.certificate().orElse(null);
        if (cert == null) listener.onNotice("no Mojang profile key available; this device will be unverified");

        CompletableFuture<JsonObject> hello = new CompletableFuture<>();
        CompletableFuture<JsonObject> ready = new CompletableFuture<>();
        WsListener wl = new WsListener(hello, ready);
        try {
            ws = http.newWebSocketBuilder().connectTimeout(TIMEOUT).buildAsync(URI.create(config.relayUrl), wl)
                    .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            JsonObject h = hello.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            byte[] nonce = Codec.unb64(h.get("nonce").getAsString(), 32, "nonce");
            Bundle bundle = Bundle.create(keys, session.uuid(), System.currentTimeMillis(), cert);
            String serverId = Auth.serverId(host, nonce, Auth.deviceFingerprint(keys.ikSig()));
            session.joinServer(serverId);
            JsonObject auth = new JsonObject();
            auth.addProperty("t", "auth");
            auth.addProperty("username", session.name());
            auth.add("bundle", GSON.toJsonTree(bundle));
            send(auth).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            JsonObject r = ready.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            if ("error".equals(r.get("t").getAsString())) throw relayError(r);
            verified = r.has("verified") && r.get("verified").getAsBoolean();
        } catch (RelayException e) {
            close();
            throw e;
        } catch (Exception e) {
            close();
            Throwable cause = e instanceof java.util.concurrent.ExecutionException ? e.getCause() : e;
            throw new TransientException("login failed: " + cause);
        }
    }

    /** Whether the relay reports this device as Mojang-verified (other players check it themselves). */
    public boolean verified() {
        return verified;
    }

    /** Relay errors carry text chosen by the relay: never let it inject formatting or extra lines. */
    private static RelayException relayError(JsonObject r) {
        return new RelayException(Codec.cleanText(r.get("code").getAsString()), Codec.cleanText(r.get("msg").getAsString()));
    }

    /**
     * Mojang's signing keys. Without them no device can be verified, so nothing is sent or accepted
     * until they are available: this throws a TransientException then.
     */
    private MojangKeys mojangKeys() {
        MojangKeys k = mojangKeys;
        if (!k.isEmpty()) return k;
        synchronized (this) {
            if (!mojangKeys.isEmpty()) return mojangKeys;
            long now = System.currentTimeMillis();
            if (now - mojangTriedMs < MOJANG_RETRY_MS) {
                throw new TransientException("Mojang's signing keys are not available yet");
            }
            mojangTriedMs = now;
            try {
                mojangKeys = MojangKeys.fromPublicKeysJson(httpGet(config.servicesUrl + "/publickeys"));
                return mojangKeys;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TransientException("interrupted");
            } catch (Exception e) {
                throw new TransientException("could not fetch Mojang's signing keys (" + e.getMessage() + ")");
            }
        }
    }

    /** Records a Mojang-confirmed name and warns the user if it changed hands. */
    private void noteName(String name, UUID uuid) {
        String warning = pins.noteName(name, uuid);
        if (warning != null) listener.onWarning(warning);
        savePins();
    }

    public UUID uuid() {
        return session.uuid();
    }

    public String deviceId() {
        return Codec.b64(keys.device);
    }

    public boolean isOpen() {
        return !closed.get() && ws != null && !ws.isOutputClosed();
    }

    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        WebSocket w = ws;
        if (w != null) w.sendClose(WebSocket.NORMAL_CLOSURE, "bye").exceptionally(t -> null);
        failPending(new TransientException("connection closed"));
        sendExec.shutdown();
        procExec.shutdown();
    }

    // ---- WebSocket plumbing -------------------------------------------------------------------

    private final class WsListener implements WebSocket.Listener {
        private final StringBuilder buf = new StringBuilder();
        private final CompletableFuture<JsonObject> hello;
        private final CompletableFuture<JsonObject> ready;

        WsListener(CompletableFuture<JsonObject> hello, CompletableFuture<JsonObject> ready) {
            this.hello = hello;
            this.ready = ready;
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String text = buf.toString();
                buf.setLength(0);
                try {
                    dispatch(JsonParser.parseString(text).getAsJsonObject());
                } catch (RuntimeException e) {
                    // ignore malformed frames
                }
            }
            w.request(1);
            return null;
        }

        private void dispatch(JsonObject m) {
            String t = m.get("t").getAsString();
            if (!hello.isDone()) {
                if (t.equals("hello")) hello.complete(m);
                return;
            }
            if (!ready.isDone()) {
                if (t.equals("ready") || t.equals("error")) ready.complete(m);
                return;
            }
            if (m.has("rid")) {
                CompletableFuture<JsonObject> f = pending.remove(m.get("rid").getAsString());
                if (f != null) {
                    f.complete(m);
                    return;
                }
            }
            switch (t) {
                case "msg" -> procExec.execute(() -> onDelivered(m));
                case "presence" -> onPresence(Codec.parseUuid(m.get("uuid").getAsString()), m.get("online").getAsBoolean());
                case "error" -> listener.onNotice("relay: " + Codec.cleanText(m.get("msg").getAsString()));
                default -> {}
            }
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onClose(WebSocket w, int status, String reason) {
            disconnected(reason == null || reason.isEmpty() ? "closed by relay" : reason);
            return null;
        }

        @Override
        public void onError(WebSocket w, Throwable error) {
            hello.completeExceptionally(error);
            ready.completeExceptionally(error);
            disconnected(String.valueOf(error.getMessage()));
        }
    }

    private void disconnected(String reason) {
        boolean wasOpen = closed.compareAndSet(false, true);
        failPending(new TransientException("disconnected: " + reason));
        sendExec.shutdown();
        procExec.shutdown();
        if (wasOpen) listener.onDisconnected(reason);
    }

    private void failPending(RuntimeException e) {
        pending.values().forEach(f -> f.completeExceptionally(e));
        pending.clear();
        synchronized (presenceWaiters) {
            presenceWaiters.values().forEach(l -> l.forEach(f -> f.complete(false)));
            presenceWaiters.clear();
        }
    }

    private CompletableFuture<Void> send(JsonObject m) {
        String text = GSON.toJson(m);
        return CompletableFuture.runAsync(() -> ws.sendText(text, true).join(), sendExec);
    }

    private CompletableFuture<JsonObject> request(JsonObject m) {
        if (closed.get()) return CompletableFuture.failedFuture(new TransientException("not connected"));
        String rid = Long.toString(nextRid.getAndIncrement());
        m.addProperty("rid", rid);
        CompletableFuture<JsonObject> f = new CompletableFuture<>();
        pending.put(rid, f);
        send(m).exceptionally(t -> {
            pending.remove(rid);
            f.completeExceptionally(new TransientException("send failed"));
            return null;
        });
        return f.orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS)
                .handle((r, t) -> {
                    pending.remove(rid);
                    if (t != null) {
                        Throwable c = t instanceof CompletionException ? t.getCause() : t;
                        if (c instanceof RuntimeException re && !(c instanceof java.util.concurrent.TimeoutException)) throw re;
                        throw new TransientException("request timed out");
                    }
                    if ("error".equals(r.get("t").getAsString())) throw relayError(r);
                    return r;
                });
    }

    // ---- presence -------------------------------------------------------------------------------

    private void onPresence(UUID u, boolean online) {
        presence.put(u, online);
        List<CompletableFuture<Boolean>> waiters;
        synchronized (presenceWaiters) {
            waiters = presenceWaiters.remove(u);
        }
        if (waiters != null) waiters.forEach(f -> f.complete(online));
        listener.onPresence(u, online);
    }

    /** Whether the player is connected to the relay right now (watches them from now on). */
    public CompletableFuture<Boolean> isOnline(UUID u) {
        boolean newlyWatched;
        synchronized (watched) {
            newlyWatched = watched.put(u, Boolean.TRUE) == null;
            while (watched.size() > WATCH_MAX) {
                UUID eldest = watched.keySet().iterator().next();
                watched.remove(eldest);
                presence.remove(eldest);
            }
        }
        Boolean known = presence.get(u);
        if (known != null && !newlyWatched) return CompletableFuture.completedFuture(known);
        CompletableFuture<Boolean> f = new CompletableFuture<>();
        synchronized (presenceWaiters) {
            presenceWaiters.computeIfAbsent(u, k -> new ArrayList<>()).add(f);
        }
        if (newlyWatched) sendWatch();
        return f.completeOnTimeout(false, 3, TimeUnit.SECONDS);
    }

    private void sendWatch() {
        JsonObject m = new JsonObject();
        m.addProperty("t", "watch");
        JsonArray users = new JsonArray();
        synchronized (watched) {
            watched.keySet().forEach(u -> users.add(u.toString()));
        }
        m.add("users", users);
        if (!closed.get()) send(m);
    }

    // ---- names and keys -----------------------------------------------------------------------

    /**
     * The uuid of a name, decided without trusting the relay: pinned names first, then Mojang.
     */
    public CompletableFuture<UUID> resolveName(String name) {
        UUID pinned = pins.uuidOf(name);
        if (pinned != null) return CompletableFuture.completedFuture(pinned);
        return CompletableFuture.supplyAsync(() -> {
            try {
                HttpResponse<String> r = http.send(HttpRequest.newBuilder(
                        URI.create(config.servicesUrl + "/minecraft/profile/lookup/name/" + name)).timeout(TIMEOUT).build(),
                        HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 404) throw new RelayException("not_found", "no Minecraft account is called " + name);
                if (r.statusCode() != 200) throw new TransientException("Mojang name lookup failed (HTTP " + r.statusCode() + ")");
                JsonObject p = JsonParser.parseString(r.body()).getAsJsonObject();
                UUID u = Codec.parseUuid(p.get("id").getAsString());
                String confirmed = p.get("name").getAsString();
                if (!Codec.isValidUsername(confirmed)) throw new TransientException("Mojang returned an unusable name");
                noteName(confirmed, u);
                return u;
            } catch (IOException e) {
                throw new TransientException("Mojang name lookup failed: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TransientException("interrupted");
            }
        });
    }

    /** Display name from pins, else Mojang; never the relay's word. */
    public String displayName(UUID u) {
        String n = pins.nameOf(u);
        if (n != null) return n;
        try {
            JsonObject p = JsonParser.parseString(httpGet(config.sessionUrl + "/session/minecraft/profile/" + Codec.plainUuid(u)))
                    .getAsJsonObject();
            if (Codec.parseUuid(p.get("id").getAsString()).equals(u)) {
                String name = p.get("name").getAsString();
                if (Codec.isValidUsername(name)) {
                    noteName(name, u);
                    return name;
                }
            }
        } catch (Exception e) {
            // fall through
        }
        return u.toString();
    }

    /** A player's devices from the relay, checked against our pins. */
    public CompletableFuture<Peer> lookup(UUID u) {
        JsonObject m = new JsonObject();
        m.addProperty("t", "keys");
        m.addProperty("user", u.toString());
        return request(m).thenApplyAsync(r -> {
            if (!Codec.parseUuid(r.get("uuid").getAsString()).equals(u)) {
                throw new ProtocolException("the relay answered with keys for a different account; refusing");
            }
            List<Bundle> bundles = new ArrayList<>();
            for (JsonElement e : r.getAsJsonArray("devices")) bundles.add(GSON.fromJson(e, Bundle.class));
            List<Pins.Decision> decisions = pins.evaluate(u, bundles, mojangKeys(), System.currentTimeMillis());
            savePins();
            String name = displayName(u);
            List<String> notes = new ArrayList<>();
            for (Pins.Decision d : decisions) {
                if (d.fresh()) notes.add(name + " device " + shortId(d.bundle().device()) + ": " + d.note());
            }
            return new Peer(u, name, decisions, bundles, notes);
        });
    }

    /** The first characters of a device id, as shown to the user and accepted by {@link #trust}. */
    public static String shortId(byte[] device) {
        return Codec.b64(device).substring(0, 8);
    }

    /**
     * Trusts one device of a player by hand. {@code device} is its id, or the start of it, exactly
     * as {@link #lookup} lists it: the user approves a device they were shown, never "whatever the
     * relay lists right now". Meant for devices that are not Mojang-verified, after comparing
     * safety numbers. Completes with the full id of the trusted device, or fails with
     * RelayException("no_such_device").
     */
    public CompletableFuture<String> trust(UUID u, String device) {
        return lookup(u).thenApply(p -> {
            try {
                String id = pins.trustDevice(u, p.bundles(), device, System.currentTimeMillis());
                savePins();
                return id;
            } catch (IllegalArgumentException e) {
                throw new RelayException("no_such_device", e.getMessage());
            }
        });
    }

    /** Takes back every trust given by hand for a player. Returns how many devices that was. */
    public int untrust(UUID u) {
        int n = pins.untrust(u);
        savePins();
        return n;
    }

    /**
     * The safety number to compare with a player over another channel. It covers this device and
     * every device the relay lists for both accounts, used or not, so both players get the same
     * number only if they see the same devices. Fails with RelayException("no_devices") when the
     * other player has none: there is nothing to compare then.
     */
    public CompletableFuture<String> safetyNumber(UUID u) {
        if (u.equals(session.uuid())) {
            return CompletableFuture.failedFuture(new RelayException("bad_request", "a safety number is between you and another player"));
        }
        return lookup(u).thenCombine(lookup(session.uuid()), (them, me) -> {
            List<byte[]> mine = new ArrayList<>(me.devices().stream().map(d -> d.bundle().ikSig()).toList());
            mine.add(keys.ikSig()); // our own key comes from this device, never from the relay's list
            String n = Pins.safetyNumber(session.uuid(), mine, u, them.devices().stream().map(d -> d.bundle().ikSig()).toList());
            if (n == null) throw new RelayException("no_devices", them.name() + " has no devices on this relay, so there is nothing to compare");
            return n;
        });
    }

    // ---- sending --------------------------------------------------------------------------------

    /** Encrypts and sends a text message. Fails with RelayException("no_trusted_devices") if none. */
    public CompletableFuture<SendResult> sendText(UUID to, String rawText) {
        String text = Codec.cleanText(rawText);
        if (text.isBlank()) return CompletableFuture.failedFuture(new RelayException("bad_request", "nothing to send"));
        CompletableFuture<Peer> self = to.equals(session.uuid())
                ? CompletableFuture.completedFuture(null)
                : lookup(session.uuid()).exceptionally(t -> null);
        return lookup(to).thenCombine(self, (peer, me) -> {
            List<String> notes = new ArrayList<>(peer.notes());
            List<Envelope.Party> recipients = new ArrayList<>();
            for (Pins.Decision d : peer.devices()) {
                if (d.accepted()) recipients.add(new Envelope.Party(to, d.bundle().device(), d.bundle().ikDh()));
            }
            if (recipients.isEmpty()) {
                throw new RelayException("no_trusted_devices", peer.name().equals(to.toString()) || peer.devices().isEmpty()
                        ? peer.name() + " has no device on this relay"
                        : peer.name() + " has no Mojang-verified device on this relay (see /relay devices and /relay trust)");
            }
            if (me != null) {
                notes.addAll(me.notes());
                for (Pins.Decision d : me.devices()) {
                    if (d.accepted() && !Arrays.equals(d.bundle().device(), keys.device)) {
                        recipients.add(new Envelope.Party(me.uuid(), d.bundle().device(), d.bundle().ikDh()));
                    }
                }
            }
            byte[] id = Crypto.random(16);
            byte[] pt = new Envelope.Plaintext(System.currentTimeMillis() + sendClockOffsetMs, id, to, text).encode();
            Envelope env = Envelope.seal(keys, session.uuid(), recipients, id, pt);
            JsonObject m = new JsonObject();
            m.addProperty("t", "send");
            m.addProperty("to", to.toString());
            m.addProperty("id", Codec.b64(id));
            m.addProperty("env", Codec.b64(env.encode()));
            int devices = recipients.size();
            return request(m).thenApply(r -> new SendResult(r.get("id").getAsString(), r.get("online").getAsInt(), devices, notes));
        }).thenCompose(f -> f);
    }

    // ---- receiving ------------------------------------------------------------------------------

    /**
     * Handles one delivered message (on procExec). Temporary trouble (network, Mojang, the relay's
     * storage) must not cost a message: it is only confirmed, which deletes it on the relay, once
     * the outcome is final. Until then it is kept here and tried again.
     *
     * @return false if the message could not be checked yet
     */
    private boolean processIncoming(JsonObject m, boolean announce) {
        Incoming result = null;
        try {
            result = decrypt(m);
        } catch (RuntimeException e) {
            Throwable c = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
            boolean temporary = c instanceof TransientException
                    || (c instanceof RelayException r && (r.code.equals("internal") || r.code.equals("rate_limited")));
            if (temporary) {
                if (announce) listener.onNotice("a message is waiting: " + c.getMessage());
                return false;
            }
            // Bad crypto, a replay or an untrusted sender will never get better.
            if (c instanceof Expired x) {
                // Discarded without showing it; mentioned once per sender, not once per message.
                if (expiredReported.add(x.from)) {
                    listener.onNotice("discarded messages from " + x.name + " that were more than "
                            + MAX_AGE_MS / 60_000L + " minutes old");
                }
            } else if (c instanceof Blocked b) {
                // Once per device and session, so an untrusted sender cannot flood the chat.
                if (blockedReported.add(b.from + "/" + b.device)) listener.onBlocked(b.from, b.getMessage());
            } else {
                listener.onWarning("dropped a message: " + c.getMessage());
            }
        }
        JsonObject a = new JsonObject();
        a.addProperty("t", "ack");
        JsonArray ids = new JsonArray();
        ids.add(m.get("id").getAsString());
        a.add("ids", ids);
        if (!closed.get()) send(a);
        if (result != null) listener.onMessage(result);
        return true;
    }

    private void onDelivered(JsonObject m) {
        if (!deferred.isEmpty() || !processIncoming(m, true)) {
            if (deferred.size() < DEFERRED_MAX) deferred.add(m); // beyond that it still waits on the relay
            scheduleRetry();
        }
    }

    private void scheduleRetry() {
        if (retryScheduled || closed.get()) return;
        retryScheduled = true;
        try {
            procExec.schedule(() -> {
                retryScheduled = false;
                while (!deferred.isEmpty() && !closed.get()) {
                    if (!processIncoming(deferred.peek(), false)) {
                        scheduleRetry();
                        return;
                    }
                    deferred.poll();
                }
            }, DEFERRED_RETRY_MS, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // shutting down
        }
    }

    private Incoming decrypt(JsonObject m) {
        byte[] id = Codec.unb64(m.get("id").getAsString(), 16, "id");
        UUID from = Codec.parseUuid(m.get("from").getAsString());
        byte[] fromDevice = Codec.unb64(m.get("from_device").getAsString(), 16, "device");
        Envelope env = Envelope.parse(Codec.unb64(m.get("env").getAsString()));
        Peer peer = lookup(from).join();
        Pins.Decision decision = null;
        for (Pins.Decision d : peer.devices()) {
            if (Arrays.equals(d.bundle().device(), fromDevice)) decision = d;
        }
        if (decision == null) throw new ProtocolException("sender device unknown");
        if (!decision.accepted()) {
            throw new Blocked(from, shortId(fromDevice), "blocked a message from " + peer.name() + ": their device " + shortId(fromDevice) + " is "
                    + (decision.note() == null ? "not trusted" : decision.note())
                    + ". If you know it is really them: /relay verify " + peer.name() + ", then /relay trust " + peer.name()
                    + " " + shortId(fromDevice) + " and ask them to resend.");
        }
        Envelope.Party sender = new Envelope.Party(from, fromDevice, decision.bundle().ikDh());
        Envelope.Plaintext pt = Envelope.Plaintext.decode(env.open(keys, session.uuid(), sender, id));
        if (!Arrays.equals(pt.messageId(), id)) throw new ProtocolException("inner and outer message id differ");
        boolean fromSelf = from.equals(session.uuid());
        if (!fromSelf && !pt.to().equals(session.uuid())) throw new ProtocolException("message was addressed to someone else");
        long now = System.currentTimeMillis();
        // Compared without subtracting the sender's value: an extreme timestamp must not overflow.
        if (pt.timestampMs() > now + MAX_FUTURE_MS) throw new ProtocolException("timestamp is in the future");
        if (pt.timestampMs() < now - MAX_AGE_MS) throw new Expired(from, peer.name());
        switch (seen.insert(id, pt.timestampMs(), now)) {
            case DUPLICATE -> {
                return null;
            }
            case TOO_OLD -> throw new ProtocolException("older than our replay window");
            case NEW -> saveSeen();
        }
        // A new device of the sender was accepted while receiving: say so, never silently.
        peer.notes().forEach(listener::onWarning);
        String warning = decision.trust() == Bundle.Trust.UNVERIFIED
                ? "sender device is not Mojang-verified (you trusted it by hand)" : null;
        return new Incoming(Codec.b64(id), from, peer.name(), pt.to(), pt.text(), pt.timestampMs(), fromSelf, warning);
    }

    // ---- storage --------------------------------------------------------------------------------

    private String httpGet(String url) throws IOException, InterruptedException {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(TIMEOUT).build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IOException("HTTP " + r.statusCode());
        return r.body();
    }

    private static DeviceKeys loadOrCreateKeys(Path file) throws IOException {
        if (Files.exists(file)) {
            return DeviceKeys.fromStored(GSON.fromJson(Files.readString(file), DeviceKeys.Stored.class));
        }
        DeviceKeys k = DeviceKeys.generate();
        writePrivate(file, GSON.toJson(k.toStored()));
        return k;
    }

    /**
     * Reads saved pins. A file that exists but cannot be read is moved aside (never overwritten)
     * and reported; the client then starts without saved trust, which is the safe direction:
     * nothing is trusted that was not verified.
     */
    private static Pins loadPins(Path file, List<String> problems) {
        if (!Files.exists(file)) return new Pins();
        try {
            Pins p = GSON.fromJson(Files.readString(file), Pins.class);
            if (p == null) throw new IOException("empty file");
            if (p.accounts == null) p.accounts = new java.util.TreeMap<>();
            if (p.names == null) p.names = new java.util.TreeMap<>();
            p.accounts.values().removeIf(java.util.Objects::isNull);
            return p;
        } catch (Exception e) {
            String aside = file.getFileName() + ".corrupt-" + System.currentTimeMillis();
            try {
                Files.move(file, file.resolveSibling(aside));
            } catch (IOException ignored) {
                // it is replaced at the next save then
            }
            problems.add(file.getFileName() + " was damaged and has been moved aside (" + aside
                    + "); devices you trusted by hand must be trusted again");
            return new Pins();
        }
    }

    /**
     * Reads the replay history. If it is missing or damaged for a device that existed before, old
     * messages could be replays we no longer recognise: everything sent before now is refused.
     */
    private static SeenCache loadSeen(Path file, boolean newDevice, List<String> problems) {
        String problem;
        if (!Files.exists(file)) {
            if (newDevice) return new SeenCache();
            problem = "is missing";
        } else {
            try {
                SeenCache c = GSON.fromJson(Files.readString(file), SeenCache.class);
                if (c != null && c.ids != null) return c;
                problem = "is damaged";
            } catch (Exception e) {
                problem = "is damaged";
            }
        }
        problems.add(file.getFileName() + " " + problem + "; messages sent before now are refused, because they could be replays");
        return SeenCache.afterLostHistory(System.currentTimeMillis());
    }

    private void savePins() {
        // One save at a time, serialized under the lock, so saves never overlap or go backwards.
        synchronized (saveLock) {
            String json;
            synchronized (pins) {
                json = GSON.toJson(pins);
            }
            if (json.equals(pinsSaved)) return;
            if (write(config.stateDir.resolve("pins.json"), json, "trust changes are lost at restart")) pinsSaved = json;
        }
    }

    private void saveSeen() {
        synchronized (saveLock) {
            String json;
            synchronized (seen) {
                json = GSON.toJson(seen);
            }
            write(config.stateDir.resolve("seen.json"), json, "old messages could be replayed after a restart");
        }
    }

    private boolean write(Path file, String json, String consequence) {
        try {
            writePrivate(file, json);
            return true;
        } catch (IOException e) {
            listener.onWarning("could not save " + file.getFileName() + " (" + e.getMessage() + "); " + consequence);
            return false;
        }
    }

    private static final AtomicLong TMP_COUNTER = new AtomicLong();

    /** Atomically writes a file readable only by the current user (where the OS supports it). */
    static void writePrivate(Path file, String content) throws IOException {
        // Each write has its own temporary file, so two writes can never mix.
        Path tmp = file.resolveSibling(file.getFileName() + "." + ProcessHandle.current().pid() + "." + TMP_COUNTER.incrementAndGet() + ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException e) {
                // Windows: the user profile directory is already private
            }
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
