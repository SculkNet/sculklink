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
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public boolean enableUpnp = false;
    public boolean sharePresence = true;
    public boolean preferDirectP2p = true;
    public String signalRelayUrl = "https://ntfy.sh";
    public List<String> stunServers = new ArrayList<>(List.of(
        "stun:stun.l.google.com:19302",
        "stun:stun.cloudflare.com:3478"
    ));

    public static SculkLinkConfig load(Path configDir) {
        Path file = configDir.resolve("sculklink.json");
        if (Files.exists(file)) {
            try {
                SculkLinkConfig loaded = GSON.fromJson(Files.readString(file), SculkLinkConfig.class);
                if (loaded != null) {
                    if (loaded.signalRelayUrl == null || loaded.signalRelayUrl.isBlank()) {
                        loaded.signalRelayUrl = "https://ntfy.sh";
                    }
                    if (loaded.stunServers == null || loaded.stunServers.isEmpty()) {
                        loaded.stunServers = new ArrayList<>(List.of(
                            "stun:stun.l.google.com:19302",
                            "stun:stun.cloudflare.com:3478"
                        ));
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
