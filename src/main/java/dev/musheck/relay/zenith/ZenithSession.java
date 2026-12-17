package dev.musheck.relay.zenith;

import static com.zenith.Globals.CACHE;

import com.zenith.feature.api.sessionserver.SessionServerApi;
import dev.musheck.relay.core.MojangKeys;
import dev.musheck.relay.core.MojangSession;
import dev.musheck.relay.core.RelayClient;
import java.util.Optional;
import java.util.UUID;

/**
 * ZenithProxy's own Minecraft session. The access token is only used for Mojang's session
 * "join" (the same call ZenithProxy makes when it joins 2b2t) and, if ZenithProxy has no profile
 * key cached, Mojang's certificate endpoint. It is never sent to the relay.
 */
final class ZenithSession implements RelayClient.Session {
    private final UUID uuid;
    private final String name;
    private final String accessToken;

    ZenithSession(UUID uuid, String name, String accessToken) {
        this.uuid = uuid;
        this.name = name;
        this.accessToken = accessToken;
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
    public void joinServer(String serverId) {
        SessionServerApi.INSTANCE.joinServer(uuid, accessToken, serverId);
    }

    @Override
    public Optional<MojangKeys.PlayerCertificate> certificate() {
        var certs = CACHE.getChatCache().getPlayerCertificates();
        if (certs != null && certs.getExpireTimeMs() > System.currentTimeMillis() + 60_000) {
            var kp = certs.getKeyPair();
            return Optional.of(new MojangKeys.PlayerCertificate(
                kp.getPrivate(), kp.getPublic().getEncoded(), certs.getExpireTimeMs(), certs.getPublicKeySignature()));
        }
        return new MojangSession(accessToken, uuid, name, "https://sessionserver.mojang.com", "https://api.minecraftservices.com")
            .certificate();
    }
}
