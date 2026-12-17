package dev.musheck.relay.core;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/**
 * A {@link RelayClient.Session} that talks to Mojang over HTTP with an access token. For programs
 * without a Minecraft client (ZenithProxy, bots). Inside the game, use the game's own session.
 */
public final class MojangSession implements RelayClient.Session {
    private final String accessToken;
    private final UUID uuid;
    private final String name;
    private final String sessionUrl;
    private final String servicesUrl;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    public MojangSession(String accessToken, UUID uuid, String name, String sessionUrl, String servicesUrl) {
        this.accessToken = accessToken;
        this.uuid = uuid;
        this.name = name;
        this.sessionUrl = sessionUrl;
        this.servicesUrl = servicesUrl;
    }

    @Override
    public UUID uuid() {
        return uuid;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public void joinServer(String serverId) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("accessToken", accessToken);
        body.addProperty("selectedProfile", Codec.plainUuid(uuid));
        body.addProperty("serverId", serverId);
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(sessionUrl + "/session/minecraft/join"))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() / 100 != 2) throw new IllegalStateException("Mojang session join failed (HTTP " + r.statusCode() + ")");
    }

    @Override
    public Optional<MojangKeys.PlayerCertificate> certificate() {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(servicesUrl + "/player/certificates"))
                            .timeout(Duration.ofSeconds(15))
                            .header("Authorization", "Bearer " + accessToken)
                            .POST(HttpRequest.BodyPublishers.noBody())
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) return Optional.empty();
            return Optional.of(parseCertificates(r.body()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * Parses Mojang's certificates response. The PEM labels say "RSA PRIVATE/PUBLIC KEY" but the
     * contents are PKCS#8 and SubjectPublicKeyInfo, so the labels are ignored.
     */
    public static MojangKeys.PlayerCertificate parseCertificates(String json) throws Exception {
        JsonObject o = JsonParser.parseString(json).getAsJsonObject();
        JsonObject pair = o.getAsJsonObject("keyPair");
        PrivateKey priv = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pem(pair.get("privateKey").getAsString())));
        byte[] pub = pem(pair.get("publicKey").getAsString());
        Crypto.rsaPublic(pub);
        byte[] sig = Base64.getDecoder().decode(o.get("publicKeySignatureV2").getAsString().trim());
        long expires = Instant.parse(o.get("expiresAt").getAsString()).toEpochMilli();
        return new MojangKeys.PlayerCertificate(priv, pub, expires, sig);
    }

    private static byte[] pem(String s) {
        StringBuilder b = new StringBuilder();
        for (String line : s.split("\\R")) {
            if (!line.startsWith("-----")) b.append(line.trim());
        }
        return Base64.getDecoder().decode(b.toString());
    }

    /** Looks up the account behind an access token. */
    public static MojangSession fromAccessToken(String accessToken, String sessionUrl, String servicesUrl) throws Exception {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(servicesUrl + "/minecraft/profile"))
                        .timeout(Duration.ofSeconds(15))
                        .header("Authorization", "Bearer " + accessToken)
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IllegalStateException("profile lookup failed (HTTP " + r.statusCode() + ")");
        JsonObject p = JsonParser.parseString(r.body()).getAsJsonObject();
        return new MojangSession(accessToken, Codec.parseUuid(p.get("id").getAsString()), p.get("name").getAsString(), sessionUrl, servicesUrl);
    }
}
