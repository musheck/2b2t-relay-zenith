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
        RelayClient.Config cfg = new RelayClient.Config();
        cfg.relayUrl = "ws://" + addr + "/ws";
        cfg.sessionUrl = base;
        cfg.servicesUrl = base;
        cfg.stateDir = dir;
        LinkedBlockingQueue<Object> events = new LinkedBlockingQueue<>();
        RelayClient c = RelayClient.connect(cfg, MojangSession.fromAccessToken("dev:" + name, base, base), new RelayClient.Listener() {
            public void onMessage(RelayClient.Incoming m) { events.add(m); }
            public void onPresence(UUID u, boolean online) { events.add("presence " + u + " " + online); }
            public void onNotice(String t) { events.add("notice " + t); }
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

        // Presence goes offline when Bob leaves; state files are private.
        bob.client().close();
        CompletableFuture<Boolean> offline = CompletableFuture.supplyAsync(() -> {
            for (int i = 0; i < 40; i++) {
                try {
                    if (!alice.client().isOnline(bobUuid).get()) return true;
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
        alice.client().close();
    }
}
