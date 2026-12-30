package dev.musheck.relay.zenith;

import static com.github.rfresh2.EventConsumer.of;
import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.CHAT_LOG;
import static com.zenith.Globals.CONFIG;
import static com.zenith.Globals.EVENT_BUS;
import static com.zenith.Globals.EXECUTOR;
import static com.zenith.Globals.PLAYER_LISTS;
import static dev.musheck.relay.zenith.RelayPlugin.LOG;

import com.github.rfresh2.EventConsumer;
import com.zenith.Proxy;
import com.zenith.event.chat.SystemChatEvent;
import com.zenith.event.chat.WhisperChatEvent;
import com.zenith.event.client.ClientDisconnectEvent;
import com.zenith.event.client.ClientOnlineEvent;
import com.zenith.module.api.Module;
import com.zenith.network.client.ClientSession;
import com.zenith.network.codec.PacketHandler;
import com.zenith.network.codec.PacketHandlerCodec;
import com.zenith.network.codec.PacketHandlerStateCodec;
import com.zenith.util.ComponentSerializer;
import dev.musheck.relay.core.Codec;
import dev.musheck.relay.core.RelayClient;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.kyori.adventure.text.Component;
import org.geysermc.mcprotocollib.protocol.data.ProtocolState;
import org.geysermc.mcprotocollib.protocol.data.game.PlayerListEntry;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatCommandPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatCommandSignedPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatPacket;

/**
 * Keeps ZenithProxy's account connected to the relay while it is on 2b2t, routes outgoing
 * whispers (from the connected player, ZenithProxy itself, or other plugins), and turns relay
 * messages into normal whisper events, so the Discord chat relay, auto reply and other plugins
 * see them like in-game whispers.
 */
public class RelayModule extends Module {
    private static final Pattern WHISPER_CMD = Pattern.compile("^(?:w|msg|tell|whisper)\\s+([A-Za-z0-9_]{1,16})\\s+(.+)$", Pattern.DOTALL);
    private static final Pattern REPLY_CMD = Pattern.compile("^(r|reply|l|last)\\s+(.+)$", Pattern.DOTALL);
    private static final long FALLBACK_WINDOW_MS = 2500;

    private volatile RelayClient client;
    private volatile boolean connecting;
    private volatile int generation;
    private volatile long reconnectDelay = 5;
    private volatile String lastError = "";

    /** Who last messaged us / whom we last messaged (for /r and /l). */
    private volatile String lastIncoming;
    private volatile String lastOutgoing;
    /** Commands we send ourselves, which must not be intercepted again. */
    private final Set<String> bypass = ConcurrentHashMap.newKeySet();
    /** prefer = INGAME: the whisper just sent in-game, to re-send if 2b2t refuses it. */
    private volatile Pending pending;

    private record Pending(String name, UUID uuid, String text, long at) {}

    @Override
    public boolean enabledSetting() {
        return RelayPlugin.CONFIG.enabled;
    }

    @Override
    public List<EventConsumer<?>> registerEvents() {
        return List.of(
            of(ClientOnlineEvent.class, e -> connectIfOn2b2t()),
            of(ClientDisconnectEvent.class, e -> disconnect()),
            of(WhisperChatEvent.class, this::onWhisper),
            of(SystemChatEvent.class, this::onSystemChat)
        );
    }

    @Override
    public PacketHandlerCodec registerClientPacketHandlerCodec() {
        PacketHandler<ServerboundChatCommandPacket, ClientSession> plain = (p, s) -> takeOver(p.getCommand()) ? null : p;
        PacketHandler<ServerboundChatCommandSignedPacket, ClientSession> signed = (p, s) -> takeOver(p.getCommand()) ? null : p;
        return PacketHandlerCodec.clientBuilder()
            .setId("relay2b2t")
            .setPriority(-100) // outbound: before ZenithProxy's own handlers (which sign commands)
            .state(ProtocolState.GAME, PacketHandlerStateCodec.clientBuilder()
                .outbound(ServerboundChatCommandPacket.class, plain)
                .outbound(ServerboundChatCommandSignedPacket.class, signed)
                .build())
            .build();
    }

    @Override
    public void onEnable() {
        connectIfOn2b2t();
    }

    @Override
    public void onDisable() {
        disconnect();
    }

    // ---- connection ---------------------------------------------------------------------------

    boolean on2b2t() {
        var proxy = Proxy.getInstance();
        if (!proxy.isConnected()) return false;
        String address = CONFIG.client.server.address.toLowerCase(Locale.ROOT);
        return proxy.isOn2b2t() || RelayPlugin.CONFIG.extraServers.stream().anyMatch(a -> a.equalsIgnoreCase(address));
    }

    private void connectIfOn2b2t() {
        if (isEnabled() && on2b2t() && !Proxy.getInstance().isInQueue()) connect();
    }

    private void disconnect() {
        generation++;
        RelayClient c = client;
        client = null;
        if (c != null) c.close();
        pending = null;
    }

    void refresh() {
        disconnect();
        reconnectDelay = 5;
        connectIfOn2b2t();
    }

    private synchronized void connect() {
        if (connecting || client != null) return;
        ClientSession cs = Proxy.getInstance().getClient();
        if (cs == null || cs.getProfile() == null || cs.getAccessToken() == null) {
            lastError = "no Minecraft session (offline account?)";
            return;
        }
        connecting = true;
        int gen = generation;
        var session = new ZenithSession(cs.getProfile().getId(), cs.getProfile().getName(), cs.getAccessToken());
        RelayClient.Config cfg = new RelayClient.Config();
        cfg.relayUrl = RelayPlugin.CONFIG.relayUrl;
        cfg.stateDir = RelayPlugin.STATE_DIR.resolve(session.uuid().toString());
        RelayClient.connect(cfg, session, new Listener(gen)).whenComplete((c, err) -> {
            connecting = false;
            if (err != null) {
                Throwable cause = cause(err);
                lastError = String.valueOf(cause.getMessage());
                warn("relay connection failed: {}", lastError);
                if (!(cause instanceof RelayClient.RelayException re && "auth_failed".equals(re.code))) scheduleReconnect(gen);
                return;
            }
            if (gen != generation || !isEnabled() || !on2b2t()) {
                c.close();
                return;
            }
            client = c;
            lastError = "";
            reconnectDelay = 5;
            info("connected to {} as {} ({})", cfg.relayUrl, session.name(), c.verified() ? "Mojang-verified device" : "unverified device");
        });
    }

    private void scheduleReconnect(int gen) {
        long delay = reconnectDelay;
        reconnectDelay = Math.min(reconnectDelay * 2, 120);
        EXECUTOR.schedule(() -> {
            if (gen == generation && client == null) connectIfOn2b2t();
        }, delay, TimeUnit.SECONDS);
    }

    private final class Listener implements RelayClient.Listener {
        private final int gen;

        Listener(int gen) {
            this.gen = gen;
        }

        @Override
        public void onMessage(RelayClient.Incoming m) {
            if (PLAYER_LISTS.getIgnoreList().contains(m.from())) return;
            RelayClient c = client;
            PlayerListEntry self = self();
            if (m.fromSelf()) {
                // Sent from another device of this account (e.g. the 2B2T Relay mod).
                String to = nameFor(m.to(), c != null ? c.displayName(m.to()) : null);
                Component line = ChatStyle.outgoing(outgoingStyle(), RelayPlugin.CONFIG.icon, to, m.text());
                deliver(line, new WhisperChatEvent(true, self, entry(to, m.to()), line, m.text()));
            } else {
                String name = nameFor(m.from(), m.fromName());
                lastIncoming = name;
                Component line = ChatStyle.incoming(incomingStyle(), RelayPlugin.CONFIG.icon, name, m.text(), m.warning());
                deliver(line, new WhisperChatEvent(false, entry(name, m.from()), self, line, m.text()));
            }
        }

        @Override
        public void onNotice(String text) {
            info("relay: {}", text);
        }

        @Override
        public void onWarning(String text) {
            warn("relay: {}", text);
            tellPlayer(text);
        }

        @Override
        public void onBlocked(UUID from, String text) {
            warn("relay: {}", text);
            if (!PLAYER_LISTS.getIgnoreList().contains(from)) tellPlayer(text);
        }

        @Override
        public void onDisconnected(String reason) {
            if (gen != generation) return;
            client = null;
            lastError = reason;
            info("relay disconnected: {}", reason);
            scheduleReconnect(gen);
        }
    }

    /** Shows a relay whisper like an in-game one: chat log, connected player, and the whisper event. */
    private void deliver(Component line, WhisperChatEvent event) {
        if (CONFIG.client.extra.logChatMessages) CHAT_LOG.info(line);
        if (RelayPlugin.CONFIG.showToPlayer) {
            var player = Proxy.getInstance().getActivePlayer();
            if (player != null) player.sendAsyncMessage(line);
        }
        EVENT_BUS.postAsync(event);
    }

    // ---- outgoing whispers ----------------------------------------------------------------------

    /** Returns true when the relay takes over this outgoing command (it is then not sent to 2b2t). */
    private boolean takeOver(String command) {
        if (bypass.remove(command)) return false;
        if (!isEnabled() || !on2b2t()) return false;
        String target;
        String text;
        boolean reply;
        Matcher w = WHISPER_CMD.matcher(command);
        Matcher r = REPLY_CMD.matcher(command);
        if (w.matches()) {
            target = w.group(1);
            text = w.group(2);
            reply = false;
        } else if (r.matches()) {
            target = r.group(1).toLowerCase(Locale.ROOT).startsWith("r") ? lastIncoming : lastOutgoing;
            text = r.group(2);
            reply = true;
        } else {
            return false;
        }
        if (target == null) return false; // nobody to reply to yet: let 2b2t answer as usual
        Optional<PlayerListEntry> tab = tabEntry(target);
        if (tab.isEmpty()) return false; // not online on 2b2t: let 2b2t say so
        String name = tab.get().getName();
        UUID uuid = tab.get().getProfileId();
        RelayClient c = client;
        if (c == null) return false;

        if (RelayPlugin.CONFIG.prefer == RelayConfig.Prefer.INGAME) {
            pending = new Pending(name, uuid, text, System.currentTimeMillis());
            lastOutgoing = name;
            if (reply) {
                // Our /r or /l target may differ from 2b2t's (relay conversations): be explicit.
                sendInGame("w " + name + " " + text);
                return true;
            }
            return false;
        }

        sendViaRelay(c, name, uuid, text).thenAccept(sent -> {
            if (!sent) sendInGame(reply ? "w " + name + " " + text : command);
        });
        return true;
    }

    /** Sends through the relay if the player is reachable there; completes with false otherwise. */
    private CompletableFuture<Boolean> sendViaRelay(RelayClient c, String name, UUID tabUuid, String text) {
        // The tab list says who is online; Mojang (or our pins) confirms which account a name is.
        return c.resolveName(name)
            .thenCompose(uuid -> {
                if (!uuid.equals(tabUuid)) {
                    warn("tab list and Mojang disagree about {}; not using the relay", name);
                    return CompletableFuture.completedFuture(false);
                }
                return c.isOnline(uuid).thenCompose(online -> online
                    ? c.sendText(uuid, text).thenApply(res -> {
                        lastOutgoing = name;
                        for (String n : res.notes()) tellPlayer(n);
                        Component line = ChatStyle.outgoing(outgoingStyle(), RelayPlugin.CONFIG.icon, name, text);
                        deliver(line, new WhisperChatEvent(true, self(), entry(name, uuid), line, text));
                        return true;
                    })
                    : CompletableFuture.completedFuture(false));
            })
            .exceptionally(t -> {
                Throwable cause = cause(t);
                warn("relay send to {} failed: {}", name, cause.toString());
                if (cause instanceof RelayClient.RelayException re) tellPlayer(re.getMessage() + "; sending in-game");
                return false;
            });
    }

    private void sendInGame(String command) {
        ClientSession cs = Proxy.getInstance().getClient();
        if (cs == null) return;
        bypass.add(command);
        // As a "/" chat message, so ZenithProxy signs it like any other command.
        cs.sendAsync(new ServerboundChatPacket("/" + command));
    }

    // ---- in-game chat ---------------------------------------------------------------------------

    private void onWhisper(WhisperChatEvent e) {
        String plain = ComponentSerializer.serializePlain(e.component());
        boolean relayed = plain.startsWith(RelayPlugin.CONFIG.icon);
        if (e.outgoing()) {
            if (e.receiver() != null) {
                lastOutgoing = e.receiver().getName();
                Pending p = pending;
                if (p != null && p.name().equalsIgnoreCase(e.receiver().getName())) pending = null; // delivered
            }
            if (!relayed) RelayPlugin.CONFIG.outgoingStyle = ChatStyle.capture(e.component(), plain, e.message());
        } else {
            if (e.sender() != null) lastIncoming = e.sender().getName();
            if (!relayed) RelayPlugin.CONFIG.incomingStyle = ChatStyle.capture(e.component(), plain, e.message());
        }
    }

    private void onSystemChat(SystemChatEvent e) {
        Pending p = pending;
        if (p == null || System.currentTimeMillis() - p.at() > FALLBACK_WINDOW_MS || !looksUndelivered(e.message())) return;
        pending = null;
        RelayClient c = client;
        if (c == null) return;
        sendViaRelay(c, p.name(), p.uuid(), p.text()).thenAccept(sent -> {
            if (sent) tellPlayer("2b2t did not deliver that, so it went through the relay");
        });
    }

    private boolean looksUndelivered(String plain) {
        String s = plain.trim();
        for (String re : RelayPlugin.CONFIG.undeliveredPatterns) {
            try {
                if (Pattern.compile(re, Pattern.CASE_INSENSITIVE).matcher(s).matches()) return true;
            } catch (RuntimeException ignored) {
                // bad user pattern
            }
        }
        return false;
    }

    // ---- helpers --------------------------------------------------------------------------------

    RelayClient client() {
        return client;
    }

    String lastError() {
        return lastError;
    }

    /** Resolves a name to a uuid: the tab list if the player is online, else Mojang. */
    CompletableFuture<UUID> uuidOf(String name) {
        Optional<PlayerListEntry> tab = tabEntry(name);
        if (tab.isPresent()) return CompletableFuture.completedFuture(tab.get().getProfileId());
        RelayClient c = client;
        if (c != null) return c.resolveName(name);
        return CompletableFuture.failedFuture(new IllegalStateException(name + " is not online and the relay is not connected"));
    }

    private static Optional<PlayerListEntry> tabEntry(String name) {
        for (PlayerListEntry e : CACHE.getTabListCache().getEntries()) {
            if (e.getName() != null && e.getName().equalsIgnoreCase(name)) return Optional.of(e);
        }
        return Optional.empty();
    }

    private static String nameFor(UUID uuid, String fallback) {
        var tab = CACHE.getTabListCache().get(uuid);
        if (tab.isPresent() && tab.get().getName() != null) return tab.get().getName();
        return fallback != null && Codec.isValidUsername(fallback) ? fallback : uuid.toString();
    }

    private static PlayerListEntry entry(String name, UUID uuid) {
        return CACHE.getTabListCache().get(uuid).orElseGet(() -> new PlayerListEntry(name, uuid));
    }

    private static PlayerListEntry self() {
        var profile = CACHE.getProfileCache().getProfile();
        return profile == null ? null : entry(profile.getName(), profile.getId());
    }

    private static ChatStyle.Saved incomingStyle() {
        return RelayPlugin.CONFIG.incomingStyle;
    }

    private static ChatStyle.Saved outgoingStyle() {
        return RelayPlugin.CONFIG.outgoingStyle;
    }

    /** A short notice for the connected player (if any) and the log. */
    void tellPlayer(String text) {
        info(text);
        var player = Proxy.getInstance().getActivePlayer();
        if (player != null) player.sendAsyncMessage(ChatStyle.notice(text));
    }

    static Throwable cause(Throwable t) {
        return t instanceof CompletionException && t.getCause() != null ? t.getCause() : t;
    }
}
