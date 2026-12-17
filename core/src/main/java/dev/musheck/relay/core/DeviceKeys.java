package dev.musheck.relay.core;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.EdECPrivateKey;
import java.security.interfaces.XECPrivateKey;
import java.security.spec.NamedParameterSpec;

/** This install's device keys (PROTOCOL.md section 4). Only the public halves ever leave the disk. */
public final class DeviceKeys {
    public final byte[] device;
    final PrivateKey sigPrivate;
    final PrivateKey dhPrivate;
    private final byte[] sigSeed;
    private final byte[] dhSecret;
    private final byte[] ikSig;
    private final byte[] ikDh;

    private DeviceKeys(byte[] device, byte[] sigSeed, byte[] dhSecret) {
        if (device.length != 16 || sigSeed.length != 32 || dhSecret.length != 32) {
            throw new ProtocolException("bad device key lengths");
        }
        this.device = device.clone();
        this.sigSeed = sigSeed.clone();
        this.dhSecret = dhSecret.clone();
        try {
            // The JDK has no "public key from private key" API; generating with a fixed random
            // source derives exactly the same key pair as other Ed25519/X25519 implementations.
            KeyPairGenerator ed = KeyPairGenerator.getInstance("Ed25519");
            ed.initialize(NamedParameterSpec.ED25519, Crypto.fixedRandom(sigSeed));
            KeyPair edPair = ed.generateKeyPair();
            KeyPairGenerator x = KeyPairGenerator.getInstance("XDH");
            x.initialize(NamedParameterSpec.X25519, Crypto.fixedRandom(dhSecret));
            KeyPair xPair = x.generateKeyPair();
            this.sigPrivate = edPair.getPrivate();
            this.dhPrivate = xPair.getPrivate();
            this.ikSig = Crypto.ed25519Raw(edPair.getPublic());
            this.ikDh = Crypto.x25519Raw(xPair.getPublic());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Ed25519/X25519 not available", e);
        }
        if (!java.util.Arrays.equals(((EdECPrivateKey) sigPrivate).getBytes().orElseThrow(), sigSeed)
                || !java.util.Arrays.equals(((XECPrivateKey) dhPrivate).getScalar().orElseThrow(), dhSecret)) {
            throw new IllegalStateException("key derivation mismatch");
        }
    }

    public static DeviceKeys generate() {
        return new DeviceKeys(Crypto.random(16), Crypto.random(32), Crypto.random(32));
    }

    public byte[] ikSig() {
        return ikSig.clone();
    }

    public byte[] ikDh() {
        return ikDh.clone();
    }

    /** On-disk form, identical to the Rust client's `device.json`. */
    public static final class Stored {
        public int v = 1;
        public String device;
        public String sig_secret;
        public String dh_secret;
    }

    public Stored toStored() {
        Stored s = new Stored();
        s.device = Codec.b64(device);
        s.sig_secret = Codec.b64(sigSeed);
        s.dh_secret = Codec.b64(dhSecret);
        return s;
    }

    public static DeviceKeys fromStored(Stored s) {
        if (s == null || s.v != 1) throw new ProtocolException("unsupported device file");
        return new DeviceKeys(Codec.unb64(s.device, 16, "device"), Codec.unb64(s.sig_secret, 32, "sig_secret"),
                Codec.unb64(s.dh_secret, 32, "dh_secret"));
    }
}
