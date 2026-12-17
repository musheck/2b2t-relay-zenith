package dev.musheck.relay.core;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** The login proof passed to Mojang (PROTOCOL.md 3.1). */
public final class Auth {
    private Auth() {}

    /** Java's {@code new BigInteger(digest).toString(16)}, as used by Minecraft servers. */
    public static String mcHexDigest(byte[] digest) {
        return new BigInteger(digest).toString(16);
    }

    public static byte[] deviceFingerprint(byte[] ikSigPublic) {
        return Crypto.sha256(ikSigPublic);
    }

    /** {@code mcHexDigest(SHA-1(PROTO || 0 || "auth" || 0 || host || 0 || nonce || fingerprint))}. */
    public static String serverId(String host, byte[] nonce, byte[] fingerprint) {
        byte[] input = Codec.concat(
                Codec.PROTO.getBytes(StandardCharsets.UTF_8), new byte[] {0},
                "auth".getBytes(StandardCharsets.UTF_8), new byte[] {0},
                host.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8), new byte[] {0},
                nonce, fingerprint);
        return mcHexDigest(Crypto.sha1(input));
    }
}
