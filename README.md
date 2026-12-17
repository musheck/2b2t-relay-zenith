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
| `relay trust <player>` | accept a player's new devices after checking with them |
| `relay verify <player>` | safety number to compare with that player |
| `relay devices [player]` | list devices and how far they are trusted |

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
