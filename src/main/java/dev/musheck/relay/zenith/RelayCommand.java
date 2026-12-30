package dev.musheck.relay.zenith;

import static com.mojang.brigadier.arguments.StringArgumentType.getString;
import static com.mojang.brigadier.arguments.StringArgumentType.greedyString;
import static com.mojang.brigadier.arguments.StringArgumentType.word;
import static com.zenith.Globals.MODULE;
import static com.zenith.command.brigadier.ToggleArgumentType.getToggle;
import static com.zenith.command.brigadier.ToggleArgumentType.toggle;
import static dev.musheck.relay.zenith.RelayPlugin.CONFIG;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.zenith.command.api.Command;
import com.zenith.command.api.CommandCategory;
import com.zenith.command.api.CommandContext;
import com.zenith.command.api.CommandUsage;
import com.zenith.discord.Embed;
import dev.musheck.relay.core.Bundle;
import dev.musheck.relay.core.Codec;
import dev.musheck.relay.core.Pins;
import dev.musheck.relay.core.RelayClient;
import java.net.URI;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

public class RelayCommand extends Command {
    @Override
    public CommandUsage commandUsage() {
        return CommandUsage.builder()
            .name("relay")
            .category(CommandCategory.MODULE)
            .description("""
                End-to-end encrypted whispers through a 2B2T Relay.
                Whispers to players connected to the relay go through it; others go in-game as usual.
                Ignored players (`ignore` command) are also ignored on the relay.
                """)
            .usageLines(
                "on/off",
                "status",
                "prefer relay/ingame",
                "server <wss://...>",
                "addServer <address>",
                "removeServer <address>",
                "showToPlayer on/off",
                "refresh",
                "trust <player> [device]",
                "untrust <player>",
                "verify <player>",
                "devices [player]"
            )
            .build();
    }

    @Override
    public LiteralArgumentBuilder<CommandContext> register() {
        return command("relay")
            .executes(c -> {
                c.getSource().getEmbed().title("2B2T Relay");
            })
            .then(argument("toggle", toggle()).executes(c -> {
                CONFIG.enabled = getToggle(c, "toggle");
                MODULE.get(RelayModule.class).syncEnabledFromConfig();
                c.getSource().getEmbed().title("2B2T Relay " + toggleStrCaps(CONFIG.enabled));
            }))
            .then(literal("status").executes(c -> {
                c.getSource().getEmbed().title("2B2T Relay");
            }))
            .then(literal("prefer")
                .then(literal("relay").executes(c -> {
                    CONFIG.prefer = RelayConfig.Prefer.RELAY;
                    c.getSource().getEmbed().title("Preferring the relay")
                        .description("Whispers go through the relay when the player is connected to it, otherwise in-game.");
                }))
                .then(literal("ingame").executes(c -> {
                    CONFIG.prefer = RelayConfig.Prefer.INGAME;
                    c.getSource().getEmbed().title("Preferring in-game")
                        .description("Whispers go in-game; the relay is only used when 2b2t does not deliver them.");
                })))
            .then(literal("server").then(argument("url", greedyString()).executes(c -> {
                String url = getString(c, "url").trim();
                try {
                    RelayClient.host(url);
                    if (!"wss".equals(URI.create(url).getScheme())) throw new IllegalArgumentException("use a wss:// address");
                } catch (RuntimeException e) {
                    c.getSource().getEmbed().title("Invalid address").description(e.getMessage()).errorColor();
                    return ERROR;
                }
                CONFIG.relayUrl = url;
                module().refresh();
                c.getSource().getEmbed().title("Relay server set").description(url);
                return OK;
            })))
            .then(literal("addServer").then(argument("address", word()).executes(c -> {
                String a = getString(c, "address").toLowerCase(Locale.ROOT);
                if (!CONFIG.extraServers.contains(a)) CONFIG.extraServers.add(a);
                c.getSource().getEmbed().title("Added " + a).description("It now counts as 2b2t.");
            })))
            .then(literal("removeServer").then(argument("address", word()).executes(c -> {
                String a = getString(c, "address").toLowerCase(Locale.ROOT);
                CONFIG.extraServers.remove(a);
                c.getSource().getEmbed().title("Removed " + a);
            })))
            .then(literal("showToPlayer").then(argument("toggle", toggle()).executes(c -> {
                CONFIG.showToPlayer = getToggle(c, "toggle");
                c.getSource().getEmbed().title("Show relay whispers to the connected player " + toggleStrCaps(CONFIG.showToPlayer));
            })))
            .then(literal("refresh").executes(c -> {
                module().refresh();
                c.getSource().getEmbed().title("Reconnecting to the relay");
            }))
            // Only needed for a device that is not Mojang-verified: name the exact device, after
            // comparing safety numbers with its owner.
            .then(literal("trust").then(argument("player", word())
                .executes(c -> {
                    return devices(c, getString(c, "player"));
                })
                .then(argument("device", word()).executes(c -> {
                    return withClient(c, (rc, uuid) -> rc.trust(uuid, getString(c, "device")).thenApply(id ->
                        "Now using device " + id + " of " + getString(c, "player")
                            + ". Messages from it are marked as not Mojang-verified."));
                }))))
            .then(literal("untrust").then(argument("player", word()).executes(c -> {
                return withClient(c, (rc, uuid) -> CompletableFuture.completedFuture(
                    "Removed your trust for " + rc.untrust(uuid) + " device(s) of " + getString(c, "player")));
            })))
            .then(literal("verify").then(argument("player", word()).executes(c -> {
                return withClient(c, (rc, uuid) -> rc.safetyNumber(uuid).thenApply(n ->
                    "Safety number with " + getString(c, "player") + ": " + n
                        + "\nCompare it with them outside the relay (voice, Discord). It is the same for both of you;"
                        + " if it differs, do not trust any unverified device."));
            })))
            .then(literal("devices")
                .executes(c -> {
                    return devices(c, null);
                })
                .then(argument("player", word()).executes(c -> {
                    return devices(c, getString(c, "player"));
                })));
    }

    @Override
    public void defaultEmbed(Embed embed) {
        RelayModule m = module();
        RelayClient c = m.client();
        embed.primaryColor()
            .addField("Enabled", toggleStr(CONFIG.enabled))
            .addField("Server", CONFIG.relayUrl)
            .addField("Prefer", CONFIG.prefer.name().toLowerCase(Locale.ROOT))
            .addField("On 2b2t", m.on2b2t() ? "yes" : "no")
            .addField("Show to player", toggleStr(CONFIG.showToPlayer))
            .addField("Relay", c != null
                ? "connected, device " + RelayClient.shortId(Codec.unb64(c.deviceId()))
                    + (c.verified() ? " (Mojang-verified)" : " (NOT verified: others must trust this device by hand)")
                : "not connected" + (m.lastError().isEmpty() ? "" : " (" + m.lastError() + ")"));
    }

    private static RelayModule module() {
        return MODULE.get(RelayModule.class);
    }

    private int devices(com.mojang.brigadier.context.CommandContext<CommandContext> c, String player) {
        RelayClient rc = module().client();
        if (rc == null) return fail(c, "Not connected to the relay");
        try {
            CompletableFuture<UUID> uuid = player == null ? CompletableFuture.completedFuture(rc.uuid()) : module().uuidOf(player);
            RelayClient.Peer p = uuid.thenCompose(rc::lookup).get(20, TimeUnit.SECONDS);
            StringBuilder sb = new StringBuilder();
            boolean unused = false;
            for (Pins.Decision d : p.devices()) {
                sb.append(RelayClient.shortId(d.bundle().device()))
                    .append(d.trust() == Bundle.Trust.VERIFIED ? "  Mojang-verified" : "  NOT verified")
                    .append(d.accepted() ? ", used" : ", NOT used")
                    .append(d.note() == null ? "" : " (" + d.note() + ")")
                    .append('\n');
                unused |= !d.accepted();
            }
            if (unused) {
                sb.append("To use a device that is not verified: relay verify ").append(p.name())
                    .append(", then relay trust ").append(p.name()).append(" <device>");
            }
            c.getSource().getEmbed().title("Devices of " + p.name()).description(sb.isEmpty() ? "none on this relay" : sb.toString());
            return OK;
        } catch (Exception e) {
            return fail(c, message(e));
        }
    }

    private int withClient(com.mojang.brigadier.context.CommandContext<CommandContext> c,
                           BiFunction<RelayClient, UUID, CompletableFuture<String>> action) {
        RelayClient rc = module().client();
        if (rc == null) return fail(c, "Not connected to the relay");
        try {
            String out = module().uuidOf(getString(c, "player")).thenCompose(uuid -> action.apply(rc, uuid)).get(20, TimeUnit.SECONDS);
            c.getSource().getEmbed().title("2B2T Relay").description(out);
            return OK;
        } catch (Exception e) {
            return fail(c, message(e));
        }
    }

    private static String message(Exception e) {
        Throwable t = e instanceof java.util.concurrent.ExecutionException && e.getCause() != null ? e.getCause() : e;
        return String.valueOf(RelayModule.cause(t).getMessage());
    }

    private static int fail(com.mojang.brigadier.context.CommandContext<CommandContext> c, String text) {
        c.getSource().getEmbed().title("2B2T Relay").description(text).errorColor();
        return ERROR;
    }
}
