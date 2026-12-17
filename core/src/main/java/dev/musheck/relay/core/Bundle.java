package dev.musheck.relay.core;

import com.google.gson.annotations.SerializedName;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.util.UUID;

/** A device key bundle as it appears in JSON (PROTOCOL.md 4.1). Field names match the wire. */
public final class Bundle {
    public int v = 1;
    public String uuid;
    public String device;
    public String ik_sig;
    public String ik_dh;
    public long created;
    public MojangBlock mojang;
    public String binding;
    @SerializedName("self")
    public String selfSig;

    public static final class MojangBlock {
        public String key;
        public long expires;
        public String sig;
    }

    public enum Trust { VERIFIED, UNVERIFIED }

    /** A bundle whose fields are decoded and whose self-signature is valid. */
    public record Parsed(UUID uuid, byte[] device, byte[] ikSig, byte[] ikDh, long created, Bundle source) {}

    static byte[] bindingBytes(UUID uuid, byte[] device, byte[] ikSig, byte[] ikDh, long created) {
        return Codec.concat(
                Codec.PROTO.getBytes(StandardCharsets.UTF_8), new byte[] {0},
                "bundle".getBytes(StandardCharsets.UTF_8), new byte[] {0},
                Codec.uuidBytes(uuid), device, ikSig, ikDh, Codec.longBytes(created));
    }

    /** Builds and signs a fresh bundle; pass the player certificate to make it Mojang-verified. */
    public static Bundle create(DeviceKeys keys, UUID uuid, long createdMs, MojangKeys.PlayerCertificate cert) {
        byte[] ikSig = keys.ikSig();
        byte[] ikDh = keys.ikDh();
        byte[] data = bindingBytes(uuid, keys.device, ikSig, ikDh, createdMs);
        Bundle b = new Bundle();
        b.uuid = uuid.toString();
        b.device = Codec.b64(keys.device);
        b.ik_sig = Codec.b64(ikSig);
        b.ik_dh = Codec.b64(ikDh);
        b.created = createdMs;
        b.selfSig = Codec.b64(Crypto.ed25519Sign(keys.sigPrivate, data));
        if (cert != null) {
            MojangBlock m = new MojangBlock();
            m.key = Codec.b64(cert.publicKeyDer());
            m.expires = cert.expiresMs();
            m.sig = Codec.b64(cert.signatureV2());
            b.mojang = m;
            b.binding = Codec.b64(Crypto.rsaSign("SHA256withRSA", cert.privateKey(), data));
        }
        return b;
    }

    /** Decodes all fields and checks the Ed25519 self-signature (not the Mojang part). */
    public Parsed parse() {
        if (v != 1) throw new ProtocolException("unsupported bundle version");
        UUID u = Codec.parseUuid(uuid);
        byte[] dev = Codec.unb64(device, 16, "device");
        byte[] sig = Codec.unb64(ik_sig, 32, "ik_sig");
        byte[] dh = Codec.unb64(ik_dh, 32, "ik_dh");
        byte[] self = Codec.unb64(selfSig, 64, "self");
        if (!Crypto.ed25519Verify(sig, bindingBytes(u, dev, sig, dh, created), self)) {
            throw new ProtocolException("bad bundle self-signature");
        }
        if (java.util.Arrays.equals(dh, new byte[32])) throw new ProtocolException("bad ik_dh");
        if ((mojang == null) != (binding == null)) {
            throw new ProtocolException("mojang and binding must be present together");
        }
        return new Parsed(u, dev, sig, dh, created, this);
    }

    /** Full verification (PROTOCOL.md 4.3). Throws for a Mojang block that does not check out. */
    public static Trust trust(Parsed p, MojangKeys mojangKeys) {
        Bundle b = p.source();
        if (b.mojang == null) return Trust.UNVERIFIED;
        byte[] keyDer = Codec.unb64(b.mojang.key);
        if (!mojangKeys.verifyCertificate(p.uuid(), b.mojang.expires, keyDer, Codec.unb64(b.mojang.sig))) {
            throw new ProtocolException("bad Mojang certificate");
        }
        if (p.created() > b.mojang.expires) throw new ProtocolException("bundle created after certificate expiry");
        PublicKey profileKey = Crypto.rsaPublic(keyDer);
        byte[] data = bindingBytes(p.uuid(), p.device(), p.ikSig(), p.ikDh(), p.created());
        if (!Crypto.rsaVerify("SHA256withRSA", profileKey, data, Codec.unb64(b.binding))) {
            throw new ProtocolException("bad binding signature");
        }
        return Trust.VERIFIED;
    }
}
