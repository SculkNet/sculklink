package net.sculknet.sculklink.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.sculknet.sculklink.SculkLink;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class SculkLinkConfig {
    public static final String DEFAULT_SIGNAL_RELAY_URL = "https://sculklink-relay.salad-4fe.workers.dev";
    private static final String LEGACY_DEFAULT_SIGNAL_RELAY_URL = "https://ntfy.sh";
    private static final List<String> OLD_DEFAULT_STUN_SERVERS = List.of(
        "stun:stun.l.google.com:19302",
        "stun:stun.cloudflare.com:3478"
    );
    private static final String DEFAULT_STUN_SERVER = "stun:stun.cloudflare.com:3478";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public boolean enableUpnp = false;
    public boolean sharePresence = true;
    public boolean preferDirectP2p = true;
    public boolean enableUdpBridge = true;
    public List<Integer> udpBridgePorts = new ArrayList<>(List.of(24454));
    public String signalRelayUrl = DEFAULT_SIGNAL_RELAY_URL;
    public List<String> stunServers = new ArrayList<>(List.of(DEFAULT_STUN_SERVER));

    public static SculkLinkConfig load(Path configDir) {
        Path file = configDir.resolve("sculklink.json");
        if (Files.exists(file)) {
            try {
                SculkLinkConfig loaded = GSON.fromJson(Files.readString(file), SculkLinkConfig.class);
                if (loaded != null) {
                    boolean migrated = false;
                    if (loaded.udpBridgePorts == null) {
                        loaded.udpBridgePorts = new ArrayList<>(List.of(24454));
                    }
                    if (loaded.signalRelayUrl == null || loaded.signalRelayUrl.isBlank()
                        || isLegacyDefaultRelay(loaded.signalRelayUrl)) {
                        loaded.signalRelayUrl = DEFAULT_SIGNAL_RELAY_URL;
                        migrated = true;
                    }
                    if (loaded.stunServers == null || loaded.stunServers.isEmpty()) {
                        loaded.stunServers = new ArrayList<>(List.of(DEFAULT_STUN_SERVER));
                    } else if (loaded.stunServers.equals(OLD_DEFAULT_STUN_SERVERS)) {
                        loaded.stunServers = new ArrayList<>(List.of(DEFAULT_STUN_SERVER));
                        migrated = true;
                    }
                    if (migrated) {
                        loaded.save(configDir);
                    }
                    return loaded;
                }
            } catch (Exception e) {
                SculkLink.LOGGER.warn("Failed to read SculkLink config, using defaults", e);
            }
        }
        SculkLinkConfig defaults = new SculkLinkConfig();
        defaults.save(configDir);
        return defaults;
    }

    private static boolean isLegacyDefaultRelay(String url) {
        String normalized = url.trim();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized.equalsIgnoreCase(LEGACY_DEFAULT_SIGNAL_RELAY_URL);
    }

    public void save(Path configDir) {
        Path file = configDir.resolve("sculklink.json");
        try {
            Files.createDirectories(configDir);
            Files.writeString(file, GSON.toJson(this));
        } catch (IOException e) {
            SculkLink.LOGGER.warn("Failed to save SculkLink config", e);
        }
    }
}
