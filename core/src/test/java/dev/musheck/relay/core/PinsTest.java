package dev.musheck.relay.core;

import static org.junit.jupiter.api.Assertions.*;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The trust rules behind security audit findings 1 to 3. Mirrors the Rust client's tests. */
class PinsTest {
    static final long FAR = 4_000_000_000_000L;
    static final UUID BOB = UUID.fromString("05050505-0505-0505-0505-050505050505");
    static MojangKeys mojang;
    static MojangKeys.PlayerCertificate cert;
    static MojangKeys.PlayerCertificate foreignCert;

    /** A fake "Mojang" and a player certificate it issued. */
    static MojangKeys.PlayerCertificate issue(KeyPair mojangPair, UUID uuid) throws Exception {
        KeyPair profile = rsa();
        byte[] der = profile.getPublic().getEncoded();
        byte[] data = Codec.concat(Codec.uuidBytes(uuid), Codec.longBytes(FAR), der);
        return new MojangKeys.PlayerCertificate(profile.getPrivate(), der, FAR, Crypto.rsaSign("SHA1withRSA", mojangPair.getPrivate(), data));
    }

    static KeyPair rsa() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        return g.generateKeyPair();
    }

    @BeforeAll
    static void keys() throws Exception {
        KeyPair m = rsa();
        mojang = new MojangKeys(List.of(m.getPublic()));
        cert = issue(m, BOB);
        foreignCert = issue(rsa(), BOB); // signed by someone who is not Mojang
    }

    static Bundle bundle(DeviceKeys k, MojangKeys.PlayerCertificate c) {
        return Bundle.create(k, BOB, 0, c);
    }

    @Test
    void unverifiedDevicesAreNeverTrustedAutomatically() {
        DeviceKeys k1 = DeviceKeys.generate();
        Bundle b1 = bundle(k1, null);
        Pins pins = new Pins();

        // First contact with an unverified device: not used, and the user is told once.
        Pins.Decision d = pins.evaluate(BOB, List.of(b1), mojang, 0).get(0);
        assertFalse(d.accepted());
        assertTrue(d.fresh() && d.note() != null);
        d = pins.evaluate(BOB, List.of(b1), mojang, 0).get(0);
        assertFalse(d.accepted());
        assertFalse(d.fresh(), "told only once");

        // After the user trusts that exact device it is used.
        String id = Codec.b64(k1.device);
        assertEquals(id, pins.trustDevice(BOB, List.of(b1), id.substring(0, 6), 0));
        assertTrue(pins.evaluate(BOB, List.of(b1), mojang, 0).get(0).accepted());

        // A second unverified device (could be the relay's) is still held back.
        Bundle b2 = bundle(DeviceKeys.generate(), null);
        List<Pins.Decision> ds = pins.evaluate(BOB, List.of(b1, b2), mojang, 0);
        assertTrue(ds.get(0).accepted());
        assertFalse(ds.get(1).accepted());

        // Trusting needs exactly one device the user names.
        assertThrows(IllegalArgumentException.class, () -> pins.trustDevice(BOB, List.of(b1, b2), "", 0));
        assertThrows(IllegalArgumentException.class, () -> pins.trustDevice(BOB, List.of(b1, b2), "!", 0));

        // Taking trust back.
        assertEquals(1, pins.untrust(BOB));
        assertFalse(pins.evaluate(BOB, List.of(b1), mojang, 0).get(0).accepted());
    }

    @Test
    void verifiedDevicesAreUsedAndRemembered() {
        DeviceKeys k1 = DeviceKeys.generate(), k2 = DeviceKeys.generate();
        Bundle b1 = bundle(k1, cert), b2 = bundle(k2, cert);
        Pins pins = new Pins();
        Pins.Decision d = pins.evaluate(BOB, List.of(b1), mojang, 0).get(0);
        assertTrue(d.accepted());
        assertNull(d.note());
        List<Pins.Decision> ds = pins.evaluate(BOB, List.of(b1, b2), mojang, 0);
        assertTrue(ds.get(0).accepted() && ds.get(1).accepted());
        assertEquals("new verified device", ds.get(1).note());
        assertFalse(pins.accounts.get(BOB.toString()).devices.get(Codec.b64(k2.device)).manual);

        // A certificate from someone who is not Mojang does not count.
        assertTrue(pins.evaluate(BOB, List.of(bundle(DeviceKeys.generate(), foreignCert)), mojang, 0).isEmpty());
        // Stale bundles are ignored.
        assertTrue(pins.evaluate(BOB, List.of(b1), mojang, Pins.MAX_BUNDLE_AGE_MS + 1).isEmpty());
    }

    @Test
    void ownDeviceIsPinnedAndAFakeOneIsNotUsed() {
        DeviceKeys me = DeviceKeys.generate();
        Pins pins = new Pins();
        pins.pinOwn(BOB, me.device, me.ikSig());
        // The relay lists a made-up "other device" of our own account next to the real one.
        List<Pins.Decision> ds = pins.evaluate(BOB, List.of(bundle(me, null), bundle(DeviceKeys.generate(), null)), mojang, 0);
        assertTrue(ds.get(0).accepted());
        assertNull(ds.get(0).note());
        assertFalse(ds.get(1).accepted());
    }

    @Test
    void version1PinsLoseAutomaticTrust() {
        DeviceKeys k = DeviceKeys.generate();
        String v1 = "{\"accounts\":{\"" + BOB + "\":{\"name\":\"Steve\",\"ever_verified\":false,\"devices\":{\""
                + Codec.b64(k.device) + "\":\"" + Codec.b64(k.ikSig()) + "\"}}},\"names\":{\"steve\":\"" + BOB + "\"}}";
        Pins pins = RelayClient.GSON.fromJson(v1, Pins.class);
        assertEquals(BOB, pins.uuidOf("Steve"));
        assertFalse(pins.evaluate(BOB, List.of(bundle(k, null)), mojang, 0).get(0).accepted());
        // Written back in the new format, and readable again.
        Pins again = RelayClient.GSON.fromJson(RelayClient.GSON.toJson(pins), Pins.class);
        assertEquals(2, again.v);
        assertEquals(Codec.b64(k.ikSig()), again.accounts.get(BOB.toString()).devices.get(Codec.b64(k.device)).sig);
    }

    @Test
    void nameReuseWarns() {
        Pins p = new Pins();
        UUID a = new UUID(1, 1), b = new UUID(2, 2);
        assertNull(p.noteName("Steve", a));
        assertNull(p.noteName("steve", a));
        assertNotNull(p.noteName("STEVE", b));
        assertNull(p.nameOf(a));
        assertEquals("STEVE", p.nameOf(b));
    }

    static byte[] key(int b) {
        byte[] k = new byte[32];
        Arrays.fill(k, (byte) b);
        return k;
    }

    static UUID uuid(int b) {
        byte[] u = new byte[16];
        Arrays.fill(u, (byte) b);
        return Codec.uuidFromBytes(u);
    }

    @Test
    void safetyNumberBindsKeysToAccounts() {
        UUID alice = uuid(1), bob = uuid(2);
        byte[] a = key(1), b = key(2), x = key(9);
        String n = Pins.safetyNumber(alice, List.of(a), bob, List.of(b));
        assertEquals(n, Pins.safetyNumber(bob, List.of(b), alice, List.of(a)));
        assertEquals(Pins.safetyNumber(alice, List.of(a, x), bob, List.of(b)), Pins.safetyNumber(alice, List.of(x, a, a), bob, List.of(b)));
        // A relay in the middle shows each player its own key X as the other one's device.
        assertNotEquals(Pins.safetyNumber(alice, List.of(a), bob, List.of(x)), Pins.safetyNumber(bob, List.of(b), alice, List.of(x)));
        assertNotEquals(Pins.safetyNumber(alice, List.of(a, x), bob, List.of(b)), Pins.safetyNumber(alice, List.of(a), bob, List.of(b, x)));
        // Nothing to compare: no number.
        assertNull(Pins.safetyNumber(alice, List.of(), bob, List.of()));
        assertNull(Pins.safetyNumber(alice, List.of(a), bob, List.of()));
    }

    /** Same input and result as the Rust client's safety_number_vector test. */
    @Test
    void safetyNumberVector() {
        assertEquals("6ec36040 a19bd84d 77d011a9 51676594 67f6afa1",
                Pins.safetyNumber(uuid(1), List.of(key(1), key(3)), uuid(2), List.of(key(2))));
    }

    @Test
    void textIsCleaned() {
        assertEquals("pearl me pls ✉", Codec.cleanText("pearl me pls ✉"));
        assertEquals("hi <Notch> cfake[2Jx y", Codec.cleanText("hi\n<Notch> §cfake\u001b[2J\u202e\u2028x\ty"));
        byte[] id = new byte[16];
        Envelope.Plaintext pt = Envelope.Plaintext.decode(new Envelope.Plaintext(1, id, BOB, "a\n§4b").encode());
        assertEquals("a 4b", pt.text());
    }

    @Test
    void lostReplayHistoryRefusesOldMessages() {
        long now = 10_000_000_000L;
        SeenCache c = SeenCache.afterLostHistory(now);
        assertEquals(SeenCache.Result.TOO_OLD, c.insert(new byte[16], now - 3_600_000, now));
        assertEquals(SeenCache.Result.NEW, c.insert(new byte[16], now + 1, now));
    }
}
