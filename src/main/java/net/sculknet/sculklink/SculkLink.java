package net.sculknet.sculklink;

import net.minecraft.client.Minecraft;
import net.sculknet.sculklink.config.SculkLinkConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;

public final class SculkLink {
    public static final String MOD_ID = "sculklink";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static SculkLinkConfig config;
    private static HttpClient httpClient;
    private static boolean initialized;

    private SculkLink() {
    }

    public static synchronized void initialize() {
        if (initialized) {
            return;
        }
        initialized = true;
        LOGGER.info("Initializing SculkLink");

        Path configDir = Path.of("config");
        config = SculkLinkConfig.load(configDir);

        httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    }

    public static void onClientTick(Minecraft mc) {
        if (!initialized) {
            initialize();
        }
    }

    public static void shutdown() {
        if (!initialized) {
            return;
        }
        LOGGER.info("Shutting down SculkLink");
    }

    public static SculkLinkConfig getConfig() {
        return config;
    }
}
