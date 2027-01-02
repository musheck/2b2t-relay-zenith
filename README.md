# 2B2T Relay (ZenithProxy plugin)

End-to-end encrypted 2b2t whispers through a [2B2T Relay](https://github.com/musheck/2b2t-relay)
for ZenithProxy accounts (pearl bots and other bots), for when in-game whispers are blocked.
Works together with the 2B2T Relay Fabric mod.

- Connects ZenithProxy's account to the relay while it is online on 2b2t (or a server added with
  `relay addServer`). Login is checked with Mojang the same way a server checks it; the access
  token never goes to the relay.
- Outgoing `/w`, `/msg`, `/tell`, `/whisper`, `/r` and `/l` (`/last`), whether typed by the
  connected player, sent by ZenithProxy (e.g. auto reply) or by another plugin, go through the
  relay when the player is in the tab list and connected to the relay. Otherwise they go in-game.
- Incoming relay whispers become normal ZenithProxy whisper events, so the Discord chat relay,
  auto reply and other plugins (e.g. pearl bots) handle them like in-game whispers. They are also
  shown to the connected player in 2b2t's whisper format with a ✉ in front.
- Players on ZenithProxy's `ignore` list are ignored on the relay too.
- Messages are for the moment. While the account is not connected, a message waits for up to 15
  minutes (at most 10 per sender) and is discarded after that. Anything that arrives more than 15
  minutes after it was sent is dropped and never becomes a whisper event, so a bot that comes
  back online does not act on old commands.

## Install

Plugins only load on the **`java`** ZenithProxy release channel (not `linux`), MC 1.21.4.
Switch with `channel set java 1.21.4` if needed, then put the jar in the `plugins` folder next to
the launcher and restart ZenithProxy.

## Commands

| Command | |
|---|---|
| `relay` / `relay status` | connection state and settings |
| `relay on/off` | enable or disable the plugin |
| `relay prefer relay\|ingame` | relay first (default), or in-game first with the relay as fallback when 2b2t does not deliver |
| `relay server <wss://...>` | use your own relay (default `wss://relay.musheck.dev/ws`) |
| `relay addServer <address>` / `removeServer` | treat another server address as 2b2t |
| `relay showToPlayer on/off` | show relay whispers to the connected player (turn off if that player runs the 2B2T Relay mod, which shows them itself) |
| `relay refresh` | reconnect to the relay |
| `relay devices [player]` | list devices: Mojang-verified or not, used or not |
| `relay verify <player>` | safety number to compare with that player outside the relay |
| `relay trust <player> <device>` | use one device that is not Mojang-verified |
| `relay untrust <player>` | take that back |

## Who your messages are encrypted to

A device is only used automatically if its key is signed with that player's Mojang profile key.
The relay does not have that key, so it cannot add a device of its own to anyone's account.

Some installs cannot get a Mojang signature and show up as **NOT verified** in `relay devices`.
Messages to and from such a device are blocked until you trust that exact device with
`relay trust <player> <device>`. Before you do, compare `relay verify <player>` with the other
player outside the relay (voice chat, in person): if the numbers differ, do not trust it. A
message that was blocked is not kept, so ask them to send it again afterwards.

Versions before 0.2.0 trusted an unverified device the first time they saw a player, which let a
dishonest relay operator read messages. Update, and do not use older versions. After updating,
unverified devices you used before have to be trusted again by hand.

Settings live in `plugins/config/relay2b2t.json`; keys and pins in
`plugins/config/relay2b2t/<account uuid>/` (keep that folder private).

## Building

```sh
./gradlew build    # plugin jar in build/libs/, also runs the protocol tests in core/
./gradlew run      # runs ZenithProxy with the plugin in ./run
```

`core/` is the relay client shared with the Fabric mod (protocol, encryption, key pinning). Keep
it identical in both repositories.

## License

GPL-3.0
