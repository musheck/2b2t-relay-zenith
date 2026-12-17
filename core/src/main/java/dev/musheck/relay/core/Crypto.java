package dev.musheck.relay.core;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.EdECPublicKey;
import java.security.interfaces.XECPublicKey;
import java.security.spec.EdECPoint;
import java.security.spec.EdECPublicKeySpec;
import java.security.spec.NamedParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.security.spec.XECPublicKeySpec;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Thin wrappers over the JDK's built-in primitives (no third-party crypto). */
public final class Crypto {
    private Crypto() {}

    static final SecureRandom RANDOM = new SecureRandom();

    public static byte[] random(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    public static byte[] sha256(byte[] data) {
        return digest("SHA-256", data);
    }

    public static byte[] sha1(byte[] data) {
        return digest("SHA-1", data);
    }

    private static byte[] digest(String alg, byte[] data) {
        try {
            return MessageDigest.getInstance(alg).digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** HKDF-SHA256 (RFC 5869) for up to 32 bytes of output. */
    public static byte[] hkdfSha256(byte[] salt, byte[] ikm, byte[] info, int length) {
        if (length > 32) throw new IllegalArgumentException("length");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(salt, "HmacSHA256"));
            byte[] prk = mac.doFinal(ikm);
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(info);
            mac.update((byte) 1);
            return Arrays.copyOf(mac.doFinal(), length);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- X25519 ---------------------------------------------------------------------------------

    /** Raw 32-byte little-endian u-coordinate of an X25519 public key. */
    public static byte[] x25519Raw(PublicKey key) {
        return littleEndian(((XECPublicKey) key).getU(), 32);
    }

    public static PublicKey x25519Public(byte[] raw) {
        if (raw.length != 32) throw new ProtocolException("X25519 key length");
        byte[] copy = raw.clone();
        copy[31] &= 0x7f; // RFC 7748: ignore the top bit
        try {
            return KeyFactory.getInstance("XDH")
                    .generatePublic(new XECPublicKeySpec(NamedParameterSpec.X25519, fromLittleEndian(copy)));
        } catch (GeneralSecurityException e) {
            throw new ProtocolException("bad X25519 key", e);
        }
    }

    /** X25519; rejects the all-zero (non-contributory) result. */
    public static byte[] x25519(PrivateKey priv, byte[] peerRaw) {
        byte[] shared;
        try {
            KeyAgreement ka = KeyAgreement.getInstance("XDH");
            ka.init(priv);
            ka.doPhase(x25519Public(peerRaw), true);
            shared = ka.generateSecret();
        } catch (GeneralSecurityException e) {
            throw new ProtocolException("non-contributory X25519 result", e);
        }
        int acc = 0;
        for (byte b : shared) acc |= b;
        if (acc == 0) throw new ProtocolException("non-contributory X25519 result");
        return shared;
    }

    // ---- Ed25519 --------------------------------------------------------------------------------

    public static byte[] ed25519Raw(PublicKey key) {
        EdECPoint p = ((EdECPublicKey) key).getPoint();
        byte[] raw = littleEndian(p.getY(), 32);
        if (p.isXOdd()) raw[31] |= (byte) 0x80;
        return raw;
    }

    public static PublicKey ed25519Public(byte[] raw) {
        if (raw.length != 32) throw new ProtocolException("Ed25519 key length");
        byte[] copy = raw.clone();
        boolean xOdd = (copy[31] & 0x80) != 0;
        copy[31] &= 0x7f;
        try {
            return KeyFactory.getInstance("Ed25519")
                    .generatePublic(new EdECPublicKeySpec(NamedParameterSpec.ED25519, new EdECPoint(xOdd, fromLittleEndian(copy))));
        } catch (GeneralSecurityException e) {
            throw new ProtocolException("bad Ed25519 key", e);
        }
    }

    public static byte[] ed25519Sign(PrivateKey key, byte[] data) {
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(key);
            s.update(data);
            return s.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static boolean ed25519Verify(byte[] publicRaw, byte[] data, byte[] sig) {
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initVerify(ed25519Public(publicRaw));
            s.update(data);
            return s.verify(sig);
        } catch (GeneralSecurityException | ProtocolException e) {
            return false;
        }
    }

    // ---- RSA (Mojang certificates) --------------------------------------------------------------

    public static PublicKey rsaPublic(byte[] der) {
        try {
            return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
        } catch (GeneralSecurityException e) {
            throw new ProtocolException("bad RSA key", e);
        }
    }

    public static boolean rsaVerify(String alg, PublicKey key, byte[] data, byte[] sig) {
        try {
            Signature s = Signature.getInstance(alg);
            s.initVerify(key);
            s.update(data);
            return s.verify(sig);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    public static byte[] rsaSign(String alg, PrivateKey key, byte[] data) {
        try {
            Signature s = Signature.getInstance(alg);
            s.initSign(key, RANDOM);
            s.update(data);
            return s.sign();
        } catch (GeneralSecurityException e) {
            throw new ProtocolException("RSA signing failed", e);
        }
    }

    // ---- ChaCha20-Poly1305 ----------------------------------------------------------------------

    public static byte[] chachaSeal(byte[] key, byte[] nonce, byte[] aad, byte[] plaintext) {
        return chacha(Cipher.ENCRYPT_MODE, key, nonce, aad, plaintext);
    }

    public static byte[] chachaOpen(byte[] key, byte[] nonce, byte[] aad, byte[] ciphertext) {
        return chacha(Cipher.DECRYPT_MODE, key, nonce, aad, ciphertext);
    }

    private static byte[] chacha(int mode, byte[] key, byte[] nonce, byte[] aad, byte[] input) {
        try {
            Cipher c = Cipher.getInstance("ChaCha20-Poly1305");
            c.init(mode, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(nonce));
            c.updateAAD(aad);
            return c.doFinal(input);
        } catch (GeneralSecurityException e) {
            throw new ProtocolException("decryption failed", e);
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------

    static byte[] littleEndian(BigInteger v, int len) {
        byte[] be = v.toByteArray();
        byte[] out = new byte[len];
        for (int i = 0; i < len && i < be.length; i++) out[i] = be[be.length - 1 - i];
        return out;
    }

    static BigInteger fromLittleEndian(byte[] le) {
        byte[] be = new byte[le.length];
        for (int i = 0; i < le.length; i++) be[i] = le[le.length - 1 - i];
        return new BigInteger(1, be);
    }

    /** A SecureRandom that returns fixed bytes: lets the JDK derive public keys from stored secrets. */
    static SecureRandom fixedRandom(byte[] bytes) {
        return new SecureRandom() {
            @Override
            public void nextBytes(byte[] out) {
                if (out.length != bytes.length) throw new IllegalStateException("unexpected key size");
                System.arraycopy(bytes, 0, out, 0, out.length);
            }
        };
    }
}
