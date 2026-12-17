package dev.musheck.relay.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Key pinning (PROTOCOL.md 6.4): which of a player's devices we encrypt to and accept messages
 * from. Same JSON layout as the Rust client's pins.json.
 */
public final class Pins {
    /** Bundles are re-signed at every login; older ones belong to revoked or abandoned devices. */
    public static final long MAX_BUNDLE_AGE_MS = 31L * 86_400_000L;

    public Map<String, Account> accounts = new TreeMap<>();
    /** lower-case name → uuid it belonged to when Mojang last confirmed it. */
    public Map<String, String> names = new TreeMap<>();

    public static final class Account {
        public String name = "";
        public boolean ever_verified;
        /** b64(device) → b64(ik_sig) */
        public Map<String, String> devices = new TreeMap<>();
    }

    public record Decision(Bundle.Parsed bundle, Bundle.Trust trust, boolean accepted, String note) {}

    /**
     * Evaluates a player's devices: verified devices are pinned; unverified ones are only used if
     * already pinned or on first contact with an account that never showed a verified device; a
     * pinned device whose signing key changed is refused; stale and broken bundles are dropped.
     */
    public synchronized List<Decision> evaluate(UUID uuid, List<Bundle> bundles, MojangKeys mojang, long nowMs) {
        String key = uuid.toString();
        Account existing = accounts.get(key);
        boolean firstContact = existing == null || existing.devices.isEmpty();
        List<Bundle.Parsed> parsed = new ArrayList<>();
        List<Bundle.Trust> trusts = new ArrayList<>();
        for (Bundle b : bundles) {
            try {
                Bundle.Parsed p = b.parse();
                if (!p.uuid().equals(uuid) || nowMs - p.created() > MAX_BUNDLE_AGE_MS) continue;
                trusts.add(Bundle.trust(p, mojang));
                parsed.add(p);
            } catch (ProtocolException e) {
                // broken bundle: ignore
            }
        }
        Account acc = accounts.computeIfAbsent(key, k -> new Account());
        if (trusts.contains(Bundle.Trust.VERIFIED)) acc.ever_verified = true;
        boolean tofu = firstContact && !acc.ever_verified;
        List<Decision> out = new ArrayList<>();
        for (int i = 0; i < parsed.size(); i++) {
            Bundle.Parsed p = parsed.get(i);
            Bundle.Trust t = trusts.get(i);
            String dev = Codec.b64(p.device());
            String sig = Codec.b64(p.ikSig());
            String pinned = acc.devices.get(dev);
            boolean accepted;
            String note = null;
            if (pinned != null && !pinned.equals(sig)) {
                accepted = false;
                note = "device key changed";
            } else if (pinned != null) {
                accepted = true;
            } else if (t == Bundle.Trust.VERIFIED) {
                accepted = true;
                if (!firstContact) note = "new verified device";
            } else if (tofu) {
                accepted = true;
                note = "unverified device (trusted on first use)";
            } else {
                accepted = false;
                note = "new unverified device: use /relay trust to accept it";
            }
            if (accepted) acc.devices.put(dev, sig);
            out.add(new Decision(p, t, accepted, note));
        }
        return out;
    }

    /** Explicitly trusts every current, valid device of a player. */
    public synchronized void trustAll(UUID uuid, List<Bundle> bundles, MojangKeys mojang, long nowMs) {
        Account acc = accounts.computeIfAbsent(uuid.toString(), k -> new Account());
        for (Bundle b : bundles) {
            try {
                Bundle.Parsed p = b.parse();
                if (!p.uuid().equals(uuid) || nowMs - p.created() > MAX_BUNDLE_AGE_MS) continue;
                Bundle.trust(p, mojang);
                acc.devices.put(Codec.b64(p.device()), Codec.b64(p.ikSig()));
            } catch (ProtocolException e) {
                // skip
            }
        }
    }

    public synchronized String nameOf(UUID uuid) {
        Account a = accounts.get(uuid.toString());
        return a == null || a.name.isEmpty() ? null : a.name;
    }

    public synchronized UUID uuidOf(String name) {
        String u = names.get(name.toLowerCase(Locale.ROOT));
        return u == null ? null : Codec.parseUuid(u);
    }

    /** Records a Mojang-confirmed name; returns a warning if the name used to be someone else's. */
    public synchronized String noteName(String name, UUID uuid) {
        String u = uuid.toString();
        accounts.computeIfAbsent(u, k -> new Account()).name = name;
        String old = names.put(name.toLowerCase(Locale.ROOT), u);
        if (old != null && !old.equals(u)) {
            return "the name " + name + " now belongs to a different account (" + u + ", was " + old + ")";
        }
        return null;
    }

    /** Safety number: SHA-256 over both accounts' sorted signing keys, 5 groups of 8 hex digits. */
    public static String safetyNumber(List<byte[]> mine, List<byte[]> theirs) {
        List<byte[]> all = new ArrayList<>(mine);
        all.addAll(theirs);
        all.sort(Arrays::compareUnsigned);
        byte[] h = Crypto.sha256(Codec.concat(all.toArray(new byte[0][])));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            if (i > 0 && i % 4 == 0) sb.append(' ');
            sb.append(String.format("%02x", h[i]));
        }
        return sb.toString();
    }
}
