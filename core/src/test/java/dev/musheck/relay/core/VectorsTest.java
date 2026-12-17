package dev.musheck.relay.core;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Byte-for-byte agreement with the Rust reference implementation (vectors.json). */
class VectorsTest {
    static final Gson GSON = new Gson();
    static final JsonObject V;

    static {
        try (var in = VectorsTest.class.getResourceAsStream("/vectors.json")) {
            V = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static String s(String k) {
        return V.get(k).getAsString();
    }

    static DeviceKeys keys(String k) {
        return DeviceKeys.fromStored(GSON.fromJson(V.get(k), DeviceKeys.Stored.class));
    }

    @Test
    void mcHexDigest() {
        for (JsonElement e : V.getAsJsonArray("mc_hex")) {
            JsonObject o = e.getAsJsonObject();
            byte[] d = Crypto.sha1(o.get("input").getAsString().getBytes(StandardCharsets.UTF_8));
            assertEquals(o.get("expected").getAsString(), Auth.mcHexDigest(d));
        }
    }

    @Test
    void serverId() {
        JsonObject o = V.getAsJsonObject("server_id");
        String sid = Auth.serverId(o.get("host").getAsString(), Codec.unb64(o.get("nonce").getAsString()),
                Codec.unb64(o.get("fingerprint").getAsString()));
        assertEquals(o.get("expected").getAsString(), sid);
        assertEquals(o.get("fingerprint").getAsString(), Codec.b64(Auth.deviceFingerprint(keys("sender").ikSig())));
    }

    @Test
    void deviceKeysDeriveSamePublicKeys() {
        for (String k : List.of("sender", "recipient")) {
            JsonObject o = V.getAsJsonObject(k);
            DeviceKeys d = keys(k);
            assertEquals(o.get("ik_sig").getAsString(), Codec.b64(d.ikSig()));
            assertEquals(o.get("ik_dh").getAsString(), Codec.b64(d.ikDh()));
        }
    }

    @Test
    void bundlesMatchExactly() throws Exception {
        DeviceKeys sender = keys("sender");
        UUID uuid = Codec.parseUuid(s("sender_uuid"));
        long created = V.get("created").getAsLong();
        MojangKeys mojang = new MojangKeys(List.of(Crypto.rsaPublic(Codec.unb64(s("mojang_public_key")))));

        Bundle unverified = Bundle.create(sender, uuid, created, null);
        assertEquals(V.get("bundle_unverified"), JsonParser.parseString(GSON.toJson(unverified)));

        PrivateKey profile = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Codec.unb64(s("profile_private_key"))));
        var cert = new MojangKeys.PlayerCertificate(profile, Codec.unb64(s("profile_public_key")),
                V.get("cert_expires").getAsLong(), Codec.unb64(s("cert_signature")));
        Bundle verified = Bundle.create(sender, uuid, created, cert);
        assertEquals(V.get("bundle_verified"), JsonParser.parseString(GSON.toJson(verified)));

        // Rust-made bundles verify here.
        Bundle fromRust = GSON.fromJson(V.get("bundle_verified"), Bundle.class);
        assertEquals(Bundle.Trust.VERIFIED, Bundle.trust(fromRust.parse(), mojang));
        assertEquals(Bundle.Trust.UNVERIFIED, Bundle.trust(GSON.fromJson(V.get("bundle_unverified"), Bundle.class).parse(), mojang));
        // A different Mojang key does not.
        assertThrows(ProtocolException.class, () -> Bundle.trust(fromRust.parse(), MojangKeys.empty()));
    }

    @Test
    void opensRustEnvelope() {
        DeviceKeys sender = keys("sender");
        DeviceKeys recipient = keys("recipient");
        UUID su = Codec.parseUuid(s("sender_uuid"));
        UUID ru = Codec.parseUuid(s("recipient_uuid"));
        byte[] id = Codec.unb64(s("message_id"));
        Envelope env = Envelope.parse(Codec.unb64(s("envelope")));
        assertArrayEquals(Codec.unb64(s("envelope")), env.encode());
        byte[] pt = env.open(recipient, ru, new Envelope.Party(su, sender.device, sender.ikDh()), id);
        assertArrayEquals(Codec.unb64(s("plaintext")), pt);
        Envelope.Plaintext p = Envelope.Plaintext.decode(pt);
        assertEquals(s("text"), p.text());
        assertEquals(ru, p.to());
        assertEquals(V.get("created").getAsLong(), p.timestampMs());
        // Wrong message id (relay swapping ids) fails.
        assertThrows(ProtocolException.class,
                () -> env.open(recipient, ru, new Envelope.Party(su, sender.device, sender.ikDh()), new byte[16]));
    }

    @Test
    void javaSealRoundTripAndTamper() {
        DeviceKeys a = DeviceKeys.generate(), b1 = DeviceKeys.generate(), b2 = DeviceKeys.generate();
        UUID ua = UUID.randomUUID(), ub = UUID.randomUUID();
        byte[] id = Crypto.random(16);
        byte[] pt = new Envelope.Plaintext(1, id, ub, "hi").encode();
        Envelope env = Envelope.seal(a, ua, List.of(new Envelope.Party(ub, b1.device, b1.ikDh()),
                new Envelope.Party(ub, b2.device, b2.ikDh())), id, pt);
        Envelope back = Envelope.parse(env.encode());
        Envelope.Party sender = new Envelope.Party(ua, a.device, a.ikDh());
        assertArrayEquals(pt, back.open(b1, ub, sender, id));
        assertArrayEquals(pt, back.open(b2, ub, sender, id));
        // Claimed sender with another key, or another uuid, fails.
        assertThrows(ProtocolException.class, () -> back.open(b1, ub, new Envelope.Party(ua, a.device, b2.ikDh()), id));
        assertThrows(ProtocolException.class, () -> back.open(b1, ub, new Envelope.Party(UUID.randomUUID(), a.device, a.ikDh()), id));
        byte[] wire = env.encode();
        wire[wire.length - 1] ^= 1; // last byte belongs to b2's entry
        Envelope tampered = Envelope.parse(wire);
        assertThrows(ProtocolException.class, () -> tampered.open(b2, ub, sender, id));
        assertThrows(ProtocolException.class, () -> Envelope.parse(java.util.Arrays.copyOf(wire, wire.length + 1)));
    }

    @Test
    void lowOrderPointRejected() {
        DeviceKeys a = DeviceKeys.generate();
        assertThrows(ProtocolException.class, () -> Envelope.seal(a, UUID.randomUUID(),
                List.of(new Envelope.Party(UUID.randomUUID(), new byte[16], new byte[32])), new byte[16], new byte[0]));
    }

    @Test
    void codecStrictness() {
        assertThrows(ProtocolException.class, () -> Codec.unb64("YQ=="));
        assertThrows(ProtocolException.class, () -> Codec.unb64("+/"));
        assertEquals(UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38aaf5"), Codec.parseUuid("069a79f444e94726a5befca90e38aaf5"));
        assertTrue(Codec.isValidUsername("2b2t_fan"));
        assertFalse(Codec.isValidUsername("a b"));
    }
}
