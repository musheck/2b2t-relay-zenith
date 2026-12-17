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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A connection to a 2B2T Relay: Mojang login, key pinning, end-to-end encryption.
 * All methods are thread-safe; callbacks arrive on the client's own threads.
 */
public final class RelayClient {
    static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final long MAX_AGE_MS = 7L * 86_400_000L;
    private static final long MAX_FUTURE_MS = 5L * 60_000L;
    private static final int WATCH_MAX = 200;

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

        default void onNotice(String text) {}

        default void onDisconnected(String reason) {}
    }

    public record Incoming(String id, UUID from, String fromName, UUID to, String text, long sentMs, boolean fromSelf, String warning) {}

    public record SendResult(String id, int online, int devices, List<String> notes) {}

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
    private final ExecutorService procExec = Executors.newSingleThreadExecutor(daemon("relay-incoming"));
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
                DeviceKeys keys = loadOrCreateKeys(config.stateDir.resolve("device.json"));
                Pins pins = readJson(config.stateDir.resolve("pins.json"), Pins.class, new Pins());
                SeenCache seen = readJson(config.stateDir.resolve("seen.json"), SeenCache.class, new SeenCache());
                RelayClient c = new RelayClient(config, session, listener, keys, pins, seen);
                c.pins.noteName(session.name(), session.uuid());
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
        return uri.getHost().toLowerCase(Locale.ROOT);
    }

    private void login() throws IOException, InterruptedException {
        String host = host(config.relayUrl);
        try {
            mojangKeys = MojangKeys.fromPublicKeysJson(httpGet(config.servicesUrl + "/publickeys"));
        } catch (Exception e) {
            listener.onNotice("could not fetch Mojang's public keys; contacts will show as unverified");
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
            if ("error".equals(r.get("t").getAsString())) {
                throw new RelayException(r.get("code").getAsString(), r.get("msg").getAsString());
            }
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

    public boolean verified() {
        return verified;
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
                case "msg" -> procExec.execute(() -> processIncoming(m));
                case "presence" -> onPresence(Codec.parseUuid(m.get("uuid").getAsString()), m.get("online").getAsBoolean());
                case "error" -> listener.onNotice("relay: " + m.get("msg").getAsString());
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
                    if ("error".equals(r.get("t").getAsString())) {
                        throw new RelayException(r.get("code").getAsString(), r.get("msg").getAsString());
                    }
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
                pins.noteName(p.get("name").getAsString(), u);
                savePins();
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
                pins.noteName(name, u);
                savePins();
                return name;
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
            List<Pins.Decision> decisions = pins.evaluate(u, bundles, mojangKeys, System.currentTimeMillis());
            savePins();
            String name = displayName(u);
            List<String> notes = new ArrayList<>();
            for (Pins.Decision d : decisions) {
                if (d.note() != null) notes.add(name + " device " + Codec.b64(Arrays.copyOf(d.bundle().device(), 4)) + ": " + d.note());
            }
            return new Peer(u, name, decisions, bundles, notes);
        });
    }

    public CompletableFuture<Peer> trust(UUID u) {
        return lookup(u).thenCompose(p -> {
            pins.trustAll(u, p.bundles(), mojangKeys, System.currentTimeMillis());
            savePins();
            return lookup(u);
        });
    }

    public CompletableFuture<String> safetyNumber(UUID u) {
        return lookup(u).thenCombine(lookup(session.uuid()), (them, me) -> Pins.safetyNumber(
                me.devices().stream().filter(Pins.Decision::accepted).map(d -> d.bundle().ikSig()).toList(),
                them.devices().stream().filter(Pins.Decision::accepted).map(d -> d.bundle().ikSig()).toList()));
    }

    // ---- sending --------------------------------------------------------------------------------

    /** Encrypts and sends a text message. Fails with RelayException("no_trusted_devices") if none. */
    public CompletableFuture<SendResult> sendText(UUID to, String text) {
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
                throw new RelayException("no_trusted_devices", peer.name() + " has no device we trust yet (see /relay trust)");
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
            byte[] pt = new Envelope.Plaintext(System.currentTimeMillis(), id, to, text).encode();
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

    private void processIncoming(JsonObject m) {
        String id = m.get("id").getAsString();
        Incoming result = null;
        boolean ack = true;
        try {
            result = decrypt(m);
        } catch (TransientException e) {
            ack = false; // leave it queued; it is delivered again at the next login
            listener.onNotice("could not process a message yet (" + e.getMessage() + ")");
        } catch (RuntimeException e) {
            Throwable c = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
            if (c instanceof TransientException) {
                ack = false;
                listener.onNotice("could not process a message yet (" + c.getMessage() + ")");
            } else {
                listener.onNotice("dropped a message: " + c.getMessage());
            }
        }
        if (ack) {
            JsonObject a = new JsonObject();
            a.addProperty("t", "ack");
            JsonArray ids = new JsonArray();
            ids.add(id);
            a.add("ids", ids);
            if (!closed.get()) send(a);
        }
        if (result != null) listener.onMessage(result);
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
            throw new ProtocolException("blocked a message from " + peer.name() + ": "
                    + (decision.note() == null ? "device not trusted" : decision.note())
                    + " (after checking with them, /relay trust " + peer.name() + " and ask them to resend)");
        }
        Envelope.Party sender = new Envelope.Party(from, fromDevice, decision.bundle().ikDh());
        Envelope.Plaintext pt = Envelope.Plaintext.decode(env.open(keys, session.uuid(), sender, id));
        if (!Arrays.equals(pt.messageId(), id)) throw new ProtocolException("inner and outer message id differ");
        boolean fromSelf = from.equals(session.uuid());
        if (!fromSelf && !pt.to().equals(session.uuid())) throw new ProtocolException("message was addressed to someone else");
        long now = System.currentTimeMillis();
        if (now - pt.timestampMs() > MAX_AGE_MS || pt.timestampMs() - now > MAX_FUTURE_MS) {
            throw new ProtocolException("timestamp outside the allowed window");
        }
        switch (seen.insert(id, pt.timestampMs(), now)) {
            case DUPLICATE -> {
                return null;
            }
            case TOO_OLD -> throw new ProtocolException("older than our replay window");
            case NEW -> saveSeen();
        }
        String warning = decision.trust() == Bundle.Trust.UNVERIFIED
                ? "sender device is not Mojang-verified (trusted on first use)" : null;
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

    private static <T> T readJson(Path file, Class<T> type, T fallback) {
        try {
            if (Files.exists(file)) {
                T v = GSON.fromJson(Files.readString(file), type);
                if (v != null) return v;
            }
        } catch (Exception e) {
            // corrupted file: start fresh rather than refuse to work
        }
        return fallback;
    }

    private void savePins() {
        String json;
        synchronized (pins) {
            json = GSON.toJson(pins);
        }
        writeQuietly(config.stateDir.resolve("pins.json"), json);
    }

    private void saveSeen() {
        String json;
        synchronized (seen) {
            json = GSON.toJson(seen);
        }
        writeQuietly(config.stateDir.resolve("seen.json"), json);
    }

    private void writeQuietly(Path file, String json) {
        try {
            writePrivate(file, json);
        } catch (IOException e) {
            listener.onNotice("could not save " + file.getFileName() + ": " + e.getMessage());
        }
    }

    /** Atomically writes a file readable only by the current user (where the OS supports it). */
    static void writePrivate(Path file, String content) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException e) {
            // Windows: the user profile directory is already private
        }
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
