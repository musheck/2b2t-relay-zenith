package dev.musheck.relay.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/** Mojang's keys that sign player certificates ({@code playerCertificateKeys}). */
public final class MojangKeys {
    private final List<PublicKey> keys;

    public MojangKeys(List<PublicKey> keys) {
        this.keys = List.copyOf(keys);
    }

    public static MojangKeys empty() {
        return new MojangKeys(List.of());
    }

    /** Parses {@code GET https://api.minecraftservices.com/publickeys}. */
    public static MojangKeys fromPublicKeysJson(String json) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        List<PublicKey> out = new ArrayList<>();
        if (root.has("playerCertificateKeys")) {
            for (JsonElement e : root.getAsJsonArray("playerCertificateKeys")) {
                String b64 = e.getAsJsonObject().get("publicKey").getAsString().trim();
                out.add(Crypto.rsaPublic(Base64.getDecoder().decode(b64)));
            }
        }
        if (out.isEmpty()) throw new ProtocolException("no playerCertificateKeys");
        return new MojangKeys(out);
    }

    public boolean isEmpty() {
        return keys.isEmpty();
    }

    /** Checks Mojang's {@code publicKeySignatureV2} over {@code uuid || expires || key DER}. */
    public boolean verifyCertificate(UUID uuid, long expiresMs, byte[] profileKeyDer, byte[] sig) {
        byte[] data = Codec.concat(Codec.uuidBytes(uuid), Codec.longBytes(expiresMs), profileKeyDer);
        for (PublicKey k : keys) {
            if (Crypto.rsaVerify("SHA1withRSA", k, data, sig)) return true;
        }
        return false;
    }

    /** A player certificate as the game (or another launcher) holds it. */
    public record PlayerCertificate(PrivateKey privateKey, byte[] publicKeyDer, long expiresMs, byte[] signatureV2) {}
}
