package dev.musheck.relay.zenith;

import java.util.ArrayList;
import java.util.List;

/** {@code plugins/config/relay2b2t.json}. Changed with the {@code relay} command or by hand. */
public class RelayConfig {
    public enum Prefer { RELAY, INGAME }

    public boolean enabled = true;
    /** Relay WebSocket URL. Run your own relay and point this at it. */
    public String relayUrl = "wss://relay.musheck.dev/ws";
    /** Route whispers through the relay first, or only when 2b2t refuses to deliver them. */
    public Prefer prefer = Prefer.RELAY;
    /** Server addresses that count as 2b2t besides *.2b2t.org (e.g. another proxy in front of it). */
    public List<String> extraServers = new ArrayList<>();
    /** Show relay whispers to the player connected through ZenithProxy. Turn off if that player runs the 2B2T Relay mod. */
    public boolean showToPlayer = true;
    /** Shown in front of relay messages. */
    public String icon = "✉";
    /** 2b2t replies meaning an in-game whisper was not delivered (case-insensitive regex), used with prefer = INGAME. */
    public List<String> undeliveredPatterns = new ArrayList<>(List.of(
        "^player (is )?not online\\.?$",
        "^that player is not online\\.?$",
        "^(you )?(cannot|can't|can not) (message|whisper) (this|that) player.*",
        "^.* is not online\\.?$"));
    /** Whisper styling copied from the last real 2b2t whisper, so relay messages look the same. */
    public ChatStyle.Saved incomingStyle = new ChatStyle.Saved();
    public ChatStyle.Saved outgoingStyle = new ChatStyle.Saved();

    void normalize() {
        if (prefer == null) prefer = Prefer.RELAY;
        if (extraServers == null) extraServers = new ArrayList<>();
        if (undeliveredPatterns == null) undeliveredPatterns = new ArrayList<>();
        if (icon == null || icon.isBlank()) icon = "✉";
        if (incomingStyle == null) incomingStyle = new ChatStyle.Saved();
        if (outgoingStyle == null) outgoingStyle = new ChatStyle.Saved();
        if (relayUrl == null || relayUrl.isBlank()) relayUrl = "wss://relay.musheck.dev/ws";
    }
}
