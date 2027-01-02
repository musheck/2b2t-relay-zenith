package dev.musheck.relay.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Talks to a real relay started with {@code 2b2t-relay dev --listen 127.0.0.1:18081}:
 * {@code RELAY_DEV=127.0.0.1:18081 ./gradlew :core:test}.
 */
@EnabledIfEnvironmentVariable(named = "RELAY_DEV", matches = ".+")
class LiveRelayTest {
    final String addr = System.getenv("RELAY_DEV");
    final String base = "http://" + addr + "/fake-mojang";

    record Client(RelayClient client, LinkedBlockingQueue<Object> events) {}

    Client connect(String name, Path dir) throws Exception {
        return connect(name, dir, true);
    }

    /** {@code certificate = false}: a client that cannot get a Mojang profile key, so an unverified device. */
    Client connect(String name, Path dir, boolean certificate) throws Exception {
        RelayClient.Config cfg = new RelayClient.Config();
        cfg.relayUrl = "ws://" + addr + "/ws";
        cfg.sessionUrl = base;
        cfg.servicesUrl = base;
        cfg.stateDir = dir;
        LinkedBlockingQueue<Object> events = new LinkedBlockingQueue<>();
        MojangSession real = MojangSession.fromAccessToken("dev:" + name, base, base);
        RelayClient.Session session = certificate ? real : new RelayClient.Session() {
            public UUID uuid() { return real.uuid(); }
            public String name() { return real.name(); }
            public void joinServer(String serverId) throws Exception { real.joinServer(serverId); }
            public java.util.Optional<MojangKeys.PlayerCertificate> certificate() { return java.util.Optional.empty(); }
        };
        RelayClient c = RelayClient.connect(cfg, session, new RelayClient.Listener() {
            public void onMessage(RelayClient.Incoming m) { events.add(m); }
            public void onPresence(UUID u, boolean online) { events.add("presence " + u + " " + online); }
            public void onNotice(String t) { events.add("notice " + t); }
            public void onWarning(String t) { events.add("warning " + t); }
        }).get(30, TimeUnit.SECONDS);
        return new Client(c, events);
    }

    RelayClient.Incoming nextMessage(LinkedBlockingQueue<Object> q) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            Object o = q.poll(500, TimeUnit.MILLISECONDS);
            if (o instanceof RelayClient.Incoming m) return m;
        }
        fail("no message");
        return null;
    }

    String nextWarning(LinkedBlockingQueue<Object> q) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            Object o = q.poll(500, TimeUnit.MILLISECONDS);
            assertFalse(o instanceof RelayClient.Incoming, "a message was shown: " + o);
            if (o instanceof String t && t.startsWith("warning")) return t;
        }
        fail("no warning");
        return null;
    }

    /**
     * The relay can make up a device without a Mojang signature for any account, so such a device
     * must get nothing and show nothing until the user trusts that exact device.
     */
    @Test
    void unverifiedDevicesAreNotUsedUntilTrustedByHand() throws Exception {
        Path tmp = Files.createTempDirectory("relay-live");
        String an = "JAnn" + (System.nanoTime() % 1000), cn = "JCarl" + (System.nanoTime() % 1000);
        Client alice = connect(an, tmp.resolve("a"));
        Client carl = connect(cn, tmp.resolve("c"), false);
        assertFalse(carl.client().verified());
        UUID aliceUuid = alice.client().uuid(), carlUuid = carl.client().uuid();

        // Nothing is encrypted to it...
        var refused = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> alice.client().sendText(carlUuid, "secret").get(10, TimeUnit.SECONDS));
        assertEquals("no_trusted_devices", ((RelayClient.RelayException) refused.getCause()).code);
        RelayClient.Peer peer = alice.client().lookup(carlUuid).get(10, TimeUnit.SECONDS);
        assertEquals(1, peer.devices().size());
        assertFalse(peer.devices().get(0).accepted());
        // ...and nothing from it is shown: the user gets a warning instead of the text.
        carl.client().sendText(aliceUuid, "trust me, I am Carl").get(10, TimeUnit.SECONDS);
        String warning = nextWarning(alice.events());
        assertTrue(warning.contains("blocked a message"), warning);
        assertFalse(warning.contains("trust me, I am Carl"), warning);

        // Trusting that one device by hand opens both directions.
        String id = RelayClient.shortId(peer.devices().get(0).bundle().device());
        alice.client().trust(carlUuid, id).get(10, TimeUnit.SECONDS);
        alice.client().sendText(carlUuid, "now you get it").get(10, TimeUnit.SECONDS);
        assertEquals("now you get it", nextMessage(carl.events()).text());
        carl.client().sendText(aliceUuid, "thanks").get(10, TimeUnit.SECONDS);
        assertEquals("thanks", nextMessage(alice.events()).text());

        // The unverified client keeps trusting its own device across a restart.
        carl.client().close();
        Client carl2 = connect(cn, tmp.resolve("c"), false);
        carl2.client().sendText(aliceUuid, "back").get(10, TimeUnit.SECONDS);
        assertEquals("back", nextMessage(alice.events()).text());

        // Taking the trust back closes it again.
        assertEquals(1, alice.client().untrust(carlUuid));
        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> alice.client().sendText(carlUuid, "secret").get(10, TimeUnit.SECONDS));
        alice.client().close();
        carl2.client().close();
    }

    /**
     * A message that was sent more than 15 minutes ago is discarded: not shown, not handed to a
     * bot, and mentioned once per sender instead of once per message.
     */
    @Test
    void messagesOlderThanFifteenMinutesAreDiscarded() throws Exception {
        Path tmp = Files.createTempDirectory("relay-live");
        String an = "JAmy" + (System.nanoTime() % 1000), bn = "JBen" + (System.nanoTime() % 1000);
        Client amy = connect(an, tmp.resolve("a"));
        Client ben = connect(bn, tmp.resolve("b"));
        UUID benUuid = ben.client().uuid();

        amy.client().sendClockOffsetMs = -16 * 60_000L;
        amy.client().sendText(benUuid, "old 1").get(10, TimeUnit.SECONDS);
        amy.client().sendClockOffsetMs = -3 * 3_600_000L;
        amy.client().sendText(benUuid, "old 2").get(10, TimeUnit.SECONDS);
        amy.client().sendClockOffsetMs = -14 * 60_000L;
        amy.client().sendText(benUuid, "recent").get(10, TimeUnit.SECONDS);

        int notes = 0;
        RelayClient.Incoming shown = null;
        long deadline = System.currentTimeMillis() + 10_000;
        while (shown == null && System.currentTimeMillis() < deadline) {
            Object o = ben.events().poll(500, TimeUnit.MILLISECONDS);
            if (o instanceof RelayClient.Incoming m) shown = m;
            else if (o instanceof String t && t.contains("15 minutes old")) notes++;
            else assertFalse(o instanceof String t && t.startsWith("warning"), String.valueOf(o));
        }
        assertNotNull(shown, "the recent message never arrived");
        assertEquals("recent", shown.text());
        assertEquals(1, notes);
        for (Object o; (o = ben.events().poll(1, TimeUnit.SECONDS)) != null; ) {
            assertFalse(o instanceof RelayClient.Incoming, "an old message was shown: " + o);
        }
        amy.client().close();
        ben.client().close();
    }

    @Test
    void javaClientsTalkThroughRustRelay() throws Exception {
        Path tmp = Files.createTempDirectory("relay-live");
        String an = "JAlice" + (System.nanoTime() % 1000), bn = "JBob" + (System.nanoTime() % 1000);
        Client alice = connect(an, tmp.resolve("a"));
        Client bob = connect(bn, tmp.resolve("b"));
        assertTrue(alice.client().verified(), "fake Mojang issues certificates, so the device is verified");

        UUID bobUuid = alice.client().resolveName(bn).get(10, TimeUnit.SECONDS);
        assertEquals(bob.client().uuid(), bobUuid);
        assertTrue(alice.client().isOnline(bobUuid).get(10, TimeUnit.SECONDS));

        RelayClient.SendResult r = alice.client().sendText(bobUuid, "load my pearl ✉").get(10, TimeUnit.SECONDS);
        assertEquals(1, r.online());
        RelayClient.Incoming m = nextMessage(bob.events());
        assertEquals("load my pearl ✉", m.text());
        assertEquals(an, m.fromName());
        assertNull(m.warning());

        bob.client().sendText(alice.client().uuid(), "on it").get(10, TimeUnit.SECONDS);
        assertEquals("on it", nextMessage(alice.events()).text());

        // Both sides compute the same safety number on an honest relay.
        String number = alice.client().safetyNumber(bobUuid).get(10, TimeUnit.SECONDS);
        assertEquals(number, bob.client().safetyNumber(alice.client().uuid()).get(10, TimeUnit.SECONDS));
        assertEquals(5, number.split(" ").length);
        // Trusting by hand needs one exact device; verified devices are used without it.
        assertThrows(java.util.concurrent.ExecutionException.class, () -> alice.client().trust(bobUuid, "!").get(10, TimeUnit.SECONDS));
        RelayClient.Peer peer = alice.client().lookup(bobUuid).get(10, TimeUnit.SECONDS);
        assertTrue(peer.devices().size() == 1 && peer.devices().get(0).accepted());
        // Text is cleaned on the way out and in: no fake lines or colour codes.
        alice.client().sendText(bobUuid, "one\n<Notch> §ctwo").get(10, TimeUnit.SECONDS);
        assertEquals("one <Notch> ctwo", nextMessage(bob.events()).text());

        // A restart with the same state keeps working and sees no warnings.
        alice.client().close();
        Client alice2 = connect(an, tmp.resolve("a"));
        alice2.client().sendText(bobUuid, "back").get(10, TimeUnit.SECONDS);
        assertEquals("back", nextMessage(bob.events()).text());
        assertTrue(alice2.events().stream().noneMatch(e -> e instanceof String t && t.startsWith("warning")), alice2.events().toString());
        // A damaged pins file is moved aside and reported, never silently replaced.
        alice2.client().close();
        Files.writeString(tmp.resolve("a/pins.json"), "{ not json");
        Client alice3 = connect(an, tmp.resolve("a"));
        assertTrue(alice3.events().stream().anyMatch(e -> e instanceof String t && t.startsWith("warning") && t.contains("damaged")));
        try (var files = Files.list(tmp.resolve("a"))) {
            assertTrue(files.anyMatch(f -> f.getFileName().toString().startsWith("pins.json.corrupt-")));
        }
        final Client aliceNow = alice3;

        // Presence goes offline when Bob leaves; state files are private.
        bob.client().close();
        CompletableFuture<Boolean> offline = CompletableFuture.supplyAsync(() -> {
            for (int i = 0; i < 40; i++) {
                try {
                    if (!aliceNow.client().isOnline(bobUuid).get()) return true;
                    Thread.sleep(250);
                } catch (Exception e) {
                    return false;
                }
            }
            return false;
        });
        assertTrue(offline.get(15, TimeUnit.SECONDS));
        if (!System.getProperty("os.name").startsWith("Windows")) {
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(
                    Files.getPosixFilePermissions(tmp.resolve("a/device.json"))));
        }
        aliceNow.client().close();
    }
}
