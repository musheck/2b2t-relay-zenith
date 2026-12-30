package dev.musheck.relay.core;

import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

/** Encodings shared with the protocol (PROTOCOL.md section "conventions"). */
public final class Codec {
    private Codec() {}

    public static final String PROTO = "2b2t-relay/1";
    private static final Base64.Encoder B64E = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_]{3,16}");
    private static final Pattern B64URL = Pattern.compile("[A-Za-z0-9_-]*");

    /** base64url without padding. */
    public static String b64(byte[] data) {
        return B64E.encodeToString(data);
    }

    /** Strict base64url without padding. */
    public static byte[] unb64(String s) {
        if (s == null || !B64URL.matcher(s).matches() || s.length() % 4 == 1) {
            throw new ProtocolException("invalid base64");
        }
        return B64D.decode(s);
    }

    public static byte[] unb64(String s, int length, String what) {
        byte[] b = unb64(s);
        if (b.length != length) throw new ProtocolException("invalid length for " + what);
        return b;
    }

    public static byte[] uuidBytes(UUID u) {
        return ByteBuffer.allocate(16).putLong(u.getMostSignificantBits()).putLong(u.getLeastSignificantBits()).array();
    }

    public static UUID uuidFromBytes(byte[] b) {
        ByteBuffer bb = ByteBuffer.wrap(b);
        return new UUID(bb.getLong(), bb.getLong());
    }

    /** Parses a UUID with or without dashes. */
    public static UUID parseUuid(String s) {
        if (s == null) throw new ProtocolException("invalid uuid");
        String hex = s.replace("-", "");
        if (hex.length() != 32) throw new ProtocolException("invalid uuid");
        try {
            return uuidFromBytes(HexFormat.of().parseHex(hex));
        } catch (IllegalArgumentException e) {
            throw new ProtocolException("invalid uuid");
        }
    }

    public static String plainUuid(UUID u) {
        return u.toString().replace("-", "");
    }

    public static boolean isValidUsername(String name) {
        return name != null && USERNAME.matcher(name).matches();
    }

    /**
     * Makes message text safe to show in a chat line (PROTOCOL.md 6.3): line breaks and tabs become
     * spaces; other control characters, Minecraft's § formatting marker, Unicode line separators
     * and bidirectional overrides are removed. Without this a sender could fake extra chat lines
     * or recolour text. Applied to every received message and before sending.
     */
    public static String cleanText(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        text.codePoints().forEach(c -> {
            if (c == '\n' || c == '\r' || c == '\t') {
                sb.append(' ');
            } else if (!Character.isISOControl(c) && c != 0xA7 && c != 0x2028 && c != 0x2029
                    && !(c >= 0x202A && c <= 0x202E) && !(c >= 0x2066 && c <= 0x2069)) {
                sb.appendCodePoint(c);
            }
        });
        return sb.toString();
    }

    static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        ByteBuffer bb = ByteBuffer.allocate(n);
        for (byte[] p : parts) bb.put(p);
        return bb.array();
    }

    static byte[] longBytes(long v) {
        return ByteBuffer.allocate(8).putLong(v).array();
    }
}
