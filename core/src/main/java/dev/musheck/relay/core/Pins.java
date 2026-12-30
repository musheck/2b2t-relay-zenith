package dev.musheck.relay.core;

import com.google.gson.JsonDeserializer;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Key pinning (PROTOCOL.md 6.4): which of a player's devices we encrypt to and accept messages
 * from. Same JSON layout as the Rust client's pins.json.
 *
 * <p>The relay is not trusted here. It can invent devices for any account, but it cannot forge a
 * Mojang-verified one, so only verified devices are used automatically. An unverified device is
 * used only after the user trusted that exact device by hand.
 */
public final class Pins {
    /** Bundles are re-signed at every login; older ones belong to revoked or abandoned devices. */
    public static final long MAX_BUNDLE_AGE_MS = 31L * 86_400_000L;

    /** File format version (2). Version 1 files are read and upgraded. */
    public int v = 2;
    public Map<String, Account> accounts = new TreeMap<>();
    /** lower-case name → uuid it belonged to when Mojang last confirmed it. */
    public Map<String, String> names = new TreeMap<>();
    /** Devices the user was already told about in this session, so notes are not repeated. */
    private final transient Set<String> noted = new HashSet<>();

    public static final class Account {
        public String name = "";
        /** b64(device) → what we know about it. */
        public Map<String, Device> devices = new TreeMap<>();
    }

    public static final class Device {
        /** b64(ik_sig): the device's signing key when we first saw it. */
        public String sig;
        /** Trusted by the user by hand (or this very device). Only this makes an unverified device usable. */
        public boolean manual;

        Device(String sig, boolean manual) {
            this.sig = sig;
            this.manual = manual;
        }
    }

    /**
     * Version 1 stored just the signing key. Those pins were given automatically ("trust on first
     * use"), so they are read as not manual: an unverified device has to be trusted again.
     */
    static final JsonDeserializer<Device> DEVICE_JSON = (json, type, ctx) -> {
        if (json.isJsonPrimitive()) return new Device(json.getAsString(), false);
        JsonObject o = json.getAsJsonObject();
        return new Device(o.get("sig").getAsString(), o.has("manual") && o.get("manual").getAsBoolean());
    };

    /**
     * @param note why a device is not used, or that it is new
     * @param fresh the note has not been shown in this session yet
     */
    public record Decision(Bundle.Parsed bundle, Bundle.Trust trust, boolean accepted, String note, boolean fresh) {}

    private Account account(UUID uuid) {
        Account a = accounts.computeIfAbsent(uuid.toString(), k -> new Account());
        if (a.devices == null) a.devices = new TreeMap<>();
        if (a.name == null) a.name = "";
        return a;
    }

    private static List<Bundle.Parsed> valid(UUID uuid, List<Bundle> bundles, long nowMs) {
        List<Bundle.Parsed> out = new ArrayList<>();
        for (Bundle b : bundles) {
            try {
                Bundle.Parsed p = b.parse();
                if (p.uuid().equals(uuid) && p.created() >= nowMs - MAX_BUNDLE_AGE_MS) out.add(p);
            } catch (RuntimeException e) {
                // broken bundle: ignore
            }
        }
        return out;
    }

    /** Records this client's own device, so it never needs approval on its own account. */
    public synchronized void pinOwn(UUID uuid, byte[] device, byte[] ikSig) {
        v = 2;
        account(uuid).devices.put(Codec.b64(device), new Device(Codec.b64(ikSig), true));
    }

    /**
     * Evaluates a player's devices as the relay lists them. {@code mojang} must hold Mojang's real
     * keys; without them nothing can be verified, so callers must not call this at all.
     *
     * <ul>
     * <li>Devices with a broken self-signature or Mojang block, or a stale bundle, are dropped.
     * <li>A pinned device whose signing key changed is refused.
     * <li>A Mojang-verified device is used and remembered.
     * <li>An unverified device is used only if the user trusted that device by hand.
     * </ul>
     *
     * There is no trust on first use: the relay can make up an unverified device for anyone,
     * including for our own account.
     */
    public synchronized List<Decision> evaluate(UUID uuid, List<Bundle> bundles, MojangKeys mojang, long nowMs) {
        v = 2;
        String key = uuid.toString();
        Account acc = account(uuid);
        boolean knownBefore = !acc.devices.isEmpty();
        List<Decision> out = new ArrayList<>();
        for (Bundle.Parsed p : valid(uuid, bundles, nowMs)) {
            Bundle.Trust t;
            try {
                t = Bundle.trust(p, mojang);
            } catch (RuntimeException e) {
                continue; // a Mojang block that does not check out
            }
            String dev = Codec.b64(p.device());
            String sig = Codec.b64(p.ikSig());
            Device pinned = acc.devices.get(dev);
            boolean accepted;
            String note = null;
            if (pinned != null && !sig.equals(pinned.sig)) {
                accepted = false;
                note = "device key changed";
            } else if (t == Bundle.Trust.VERIFIED) {
                accepted = true;
                if (pinned == null) {
                    acc.devices.put(dev, new Device(sig, false));
                    if (knownBefore) note = "new verified device";
                }
            } else if (pinned != null && pinned.manual) {
                accepted = true;
            } else {
                accepted = false;
                note = "not Mojang-verified, so it is not used (see /relay trust)";
            }
            boolean fresh = note != null && noted.add(key + "/" + dev);
            out.add(new Decision(p, t, accepted, note, fresh));
        }
        return out;
    }

    /**
     * Trusts one specific device of a player by hand (after the user compared safety numbers).
     *
     * @param device the device id, or the start of it, as shown in the device list
     * @return the full id of the device that is now trusted
     * @throws IllegalArgumentException if no device, or more than one, starts with {@code device}
     */
    public synchronized String trustDevice(UUID uuid, List<Bundle> bundles, String device, long nowMs) {
        Bundle.Parsed match = null;
        for (Bundle.Parsed p : valid(uuid, bundles, nowMs)) {
            if (device.isEmpty() || !Codec.b64(p.device()).startsWith(device)) continue;
            if (match != null) throw new IllegalArgumentException("\"" + device + "\" matches more than one device; give more characters");
            match = p;
        }
        if (match == null) throw new IllegalArgumentException("no device starts with \"" + device + "\"");
        String dev = Codec.b64(match.device());
        account(uuid).devices.put(dev, new Device(Codec.b64(match.ikSig()), true));
        return dev;
    }

    /** Takes back every trust the user gave by hand for this account. Returns how many. */
    public synchronized int untrust(UUID uuid) {
        Account a = accounts.get(uuid.toString());
        if (a == null || a.devices == null) return 0;
        int before = a.devices.size();
        a.devices.values().removeIf(d -> d.manual);
        return before - a.devices.size();
    }

    public synchronized String nameOf(UUID uuid) {
        Account a = accounts.get(uuid.toString());
        return a == null || a.name == null || a.name.isEmpty() ? null : a.name;
    }

    public synchronized UUID uuidOf(String name) {
        String u = names.get(name.toLowerCase(Locale.ROOT));
        return u == null ? null : Codec.parseUuid(u);
    }

    /**
     * Records a Mojang-confirmed name. Returns a warning for the user if the name used to belong
     * to another account: their next message to that name would otherwise silently go to someone new.
     */
    public synchronized String noteName(String name, UUID uuid) {
        String u = uuid.toString();
        account(uuid).name = name;
        String old = names.put(name.toLowerCase(Locale.ROOT), u);
        if (old != null && !old.equals(u)) {
            Account previous = accounts.get(old);
            if (previous != null) previous.name = ""; // it has another name now
            return "the name " + name + " now belongs to a different Minecraft account than before (" + u + ", was "
                    + old + "). Messages to " + name + " go to the new owner.";
        }
        return null;
    }

    /**
     * Safety number for {@code /relay verify}. Each side is hashed separately together with its
     * account, so a relay cannot make two different views look the same by putting one key on both
     * sides. Returns null when either side has no keys: there is nothing to compare then.
     *
     * @param mine signing keys ({@code ik_sig}) of my devices, any order, duplicates ignored
     * @return 5 groups of 8 hex digits; the same for both players when they see the same devices
     */
    public static String safetyNumber(UUID myUuid, List<byte[]> mine, UUID theirUuid, List<byte[]> theirs) {
        if (mine.isEmpty() || theirs.isEmpty()) return null;
        byte[] a = side(myUuid, mine), b = side(theirUuid, theirs);
        boolean myFirst = Arrays.compareUnsigned(Codec.uuidBytes(myUuid), Codec.uuidBytes(theirUuid)) <= 0;
        byte[] h = Crypto.sha256(myFirst ? Codec.concat(a, b) : Codec.concat(b, a));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            if (i > 0 && i % 4 == 0) sb.append(' ');
            sb.append(String.format("%02x", h[i]));
        }
        return sb.toString();
    }

    private static byte[] side(UUID uuid, List<byte[]> keys) {
        TreeSet<byte[]> set = new TreeSet<>(Arrays::compareUnsigned);
        set.addAll(keys);
        List<byte[]> parts = new ArrayList<>();
        parts.add("2b2t-relay/1 safety number".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        parts.add(Codec.uuidBytes(uuid));
        parts.addAll(set);
        return Crypto.sha256(Codec.concat(parts.toArray(new byte[0][])));
    }
}
