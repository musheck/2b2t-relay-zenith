package dev.musheck.relay.core;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.NamedParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** End-to-end encrypted envelopes (PROTOCOL.md section 6). */
public final class Envelope {
    public static final int VERSION = 1;
    public static final int MAX_ENTRIES = 32;
    public static final int MAX_BYTES = 16 * 1024;
    public static final int MAX_TEXT_BYTES = 1024;
    private static final int TAG_LEN = 16;
    private static final byte[] ZERO_NONCE = new byte[12];

    public record Entry(byte[] recipientDevice, byte[] eph, byte[] ciphertext) {}

    /** One end of an entry: account, device and its X25519 key. */
    public record Party(UUID uuid, byte[] device, byte[] ikDh) {}

    public final byte[] senderDevice;
    public final List<Entry> entries;

    public Envelope(byte[] senderDevice, List<Entry> entries) {
        this.senderDevice = senderDevice;
        this.entries = List.copyOf(entries);
    }

    public byte[] encode() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(VERSION);
        out.writeBytes(senderDevice);
        out.write(entries.size());
        for (Entry e : entries) {
            out.writeBytes(e.recipientDevice());
            out.writeBytes(e.eph());
            out.write(e.ciphertext().length >> 8);
            out.write(e.ciphertext().length & 0xff);
            out.writeBytes(e.ciphertext());
        }
        return out.toByteArray();
    }

    /** Strict parse: no trailing bytes, no duplicate recipients. */
    public static Envelope parse(byte[] data) {
        if (data.length > MAX_BYTES) throw new ProtocolException("envelope too large");
        ByteBuffer r = ByteBuffer.wrap(data);
        try {
            if ((r.get() & 0xff) != VERSION) throw new ProtocolException("unsupported envelope version");
            byte[] sender = take(r, 16);
            int n = r.get() & 0xff;
            if (n == 0 || n > MAX_ENTRIES) throw new ProtocolException("entry count");
            List<Entry> entries = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                byte[] dev = take(r, 16);
                byte[] eph = take(r, 32);
                int len = r.getShort() & 0xffff;
                if (len < TAG_LEN) throw new ProtocolException("ciphertext too short");
                byte[] ct = take(r, len);
                for (Entry e : entries) {
                    if (Arrays.equals(e.recipientDevice(), dev)) throw new ProtocolException("duplicate recipient");
                }
                entries.add(new Entry(dev, eph, ct));
            }
            if (r.hasRemaining()) throw new ProtocolException("trailing bytes");
            return new Envelope(sender, entries);
        } catch (java.nio.BufferUnderflowException e) {
            throw new ProtocolException("truncated envelope");
        }
    }

    private static byte[] take(ByteBuffer r, int n) {
        byte[] b = new byte[n];
        r.get(b);
        return b;
    }

    private static byte[] entryKey(byte[] dh1, byte[] dh2, byte[] eph, Party sender, Party recipient) {
        byte[] salt = Codec.concat(eph, sender.ikDh(), recipient.ikDh());
        byte[] info = Codec.concat(
                Codec.PROTO.getBytes(StandardCharsets.UTF_8), new byte[] {0},
                "msg".getBytes(StandardCharsets.UTF_8), new byte[] {0},
                Codec.uuidBytes(sender.uuid()), sender.device(),
                Codec.uuidBytes(recipient.uuid()), recipient.device());
        return Crypto.hkdfSha256(salt, Codec.concat(dh1, dh2), info, 32);
    }

    /** Encrypts {@code plaintext} once per recipient device, each with a fresh ephemeral key. */
    public static Envelope seal(DeviceKeys sender, UUID senderUuid, List<Party> recipients, byte[] messageId, byte[] plaintext) {
        if (recipients.isEmpty() || recipients.size() > MAX_ENTRIES) throw new ProtocolException("entry count");
        Party me = new Party(senderUuid, sender.device, sender.ikDh());
        List<Entry> entries = new ArrayList<>();
        for (Party r : recipients) {
            KeyPair eph;
            try {
                KeyPairGenerator g = KeyPairGenerator.getInstance("XDH");
                g.initialize(NamedParameterSpec.X25519, Crypto.RANDOM);
                eph = g.generateKeyPair();
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
            byte[] ephRaw = Crypto.x25519Raw(eph.getPublic());
            byte[] dh1 = Crypto.x25519(eph.getPrivate(), r.ikDh());
            byte[] dh2 = Crypto.x25519(sender.dhPrivate, r.ikDh());
            byte[] key = entryKey(dh1, dh2, ephRaw, me, r);
            entries.add(new Entry(r.device(), ephRaw, Crypto.chachaSeal(key, ZERO_NONCE, messageId, plaintext)));
        }
        Envelope env = new Envelope(sender.device, entries);
        if (env.encode().length > MAX_BYTES) throw new ProtocolException("envelope too large");
        return env;
    }

    /** Decrypts this device's entry. {@code sender} must come from the sender's bundle. */
    public byte[] open(DeviceKeys mine, UUID myUuid, Party sender, byte[] messageId) {
        if (!Arrays.equals(senderDevice, sender.device())) throw new ProtocolException("sender device mismatch");
        Entry entry = null;
        for (Entry e : entries) {
            if (Arrays.equals(e.recipientDevice(), mine.device)) entry = e;
        }
        if (entry == null) throw new ProtocolException("no entry for this device");
        Party me = new Party(myUuid, mine.device, mine.ikDh());
        byte[] dh1 = Crypto.x25519(mine.dhPrivate, entry.eph());
        byte[] dh2 = Crypto.x25519(mine.dhPrivate, sender.ikDh());
        byte[] key = entryKey(dh1, dh2, entry.eph(), sender, me);
        return Crypto.chachaOpen(key, ZERO_NONCE, messageId, entry.ciphertext());
    }

    /** Decrypted message contents (PROTOCOL.md 6.3). */
    public record Plaintext(long timestampMs, byte[] messageId, UUID to, String text) {
        private static final int HEADER = 1 + 1 + 8 + 16 + 16;

        public byte[] encode() {
            byte[] t = text.getBytes(StandardCharsets.UTF_8);
            if (t.length > MAX_TEXT_BYTES) throw new ProtocolException("text too long");
            return Codec.concat(new byte[] {1, 1}, Codec.longBytes(timestampMs), messageId, Codec.uuidBytes(to), t);
        }

        public static Plaintext decode(byte[] data) {
            if (data.length < HEADER) throw new ProtocolException("plaintext too short");
            if (data[0] != 1) throw new ProtocolException("unsupported plaintext version");
            if (data[1] != 1) throw new ProtocolException("unsupported message type");
            ByteBuffer b = ByteBuffer.wrap(data);
            b.position(2);
            long ts = b.getLong();
            byte[] id = take(b, 16);
            UUID to = Codec.uuidFromBytes(take(b, 16));
            byte[] t = take(b, b.remaining());
            if (t.length > MAX_TEXT_BYTES) throw new ProtocolException("text too long");
            try {
                String text = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(t))
                        .toString();
                return new Plaintext(ts, id, to, Codec.cleanText(text));
            } catch (CharacterCodingException e) {
                throw new ProtocolException("plaintext is not UTF-8");
            }
        }
    }
}
