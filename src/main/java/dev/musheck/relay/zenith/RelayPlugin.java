package dev.musheck.relay.zenith;

import com.zenith.plugin.api.Plugin;
import com.zenith.plugin.api.PluginAPI;
import com.zenith.plugin.api.ZenithProxyPlugin;
import java.nio.file.Path;
import net.kyori.adventure.text.logger.slf4j.ComponentLogger;

@Plugin(
    id = BuildConstants.PLUGIN_ID,
    version = BuildConstants.VERSION,
    description = "End-to-end encrypted 2b2t whispers through a 2B2T Relay",
    url = "https://github.com/musheck/2b2t-relay",
    authors = {"musheck"},
    mcVersions = {BuildConstants.MC_VERSION}
)
public class RelayPlugin implements ZenithProxyPlugin {
    public static RelayConfig CONFIG;
    public static ComponentLogger LOG;
    /** Device keys, pinned keys and seen message ids, per account. Keep this folder private. */
    public static final Path STATE_DIR = Path.of("plugins", "config", BuildConstants.PLUGIN_ID);

    @Override
    public void onLoad(PluginAPI api) {
        LOG = api.getLogger();
        CONFIG = api.registerConfig(BuildConstants.PLUGIN_ID, RelayConfig.class);
        CONFIG.normalize();
        api.registerModule(new RelayModule());
        api.registerCommand(new RelayCommand());
    }
}
