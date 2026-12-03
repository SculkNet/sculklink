package net.sculknet.sculklink;

import net.minecraft.client.Minecraft;
import net.sculknet.sculklink.config.SculkLinkConfig;
import net.sculknet.sculklink.mojang.DiscoveryClient;
import net.sculknet.sculklink.mojang.FriendsApiClient;
import net.sculknet.sculklink.signaling.SignalingClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

public final class SculkLink {
    public static final String MOD_ID = "sculklink";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static SculkLinkConfig config;
    private static HttpClient httpClient;
    private static DiscoveryClient discoveryClient;
    private static FriendsApiClient friendsApiClient;
    private static SignalingClient signalingClient;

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
        discoveryClient = new DiscoveryClient(httpClient);
        friendsApiClient = new FriendsApiClient(httpClient, discoveryClient, SculkLink::currentAccessToken);
        signalingClient = new SignalingClient(
            httpClient,
            discoveryClient,
            SculkLink::currentAccessToken,
            () -> config.signalRelayUrl,
            SculkLink::currentProfileId
        );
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
        try {
            if (signalingClient != null) {
                signalingClient.close();
            }
        } catch (Exception ignored) {
        }
    }

    private static String currentAccessToken() {
        Minecraft mc = Minecraft.getInstance();
        return mc != null && mc.getUser() != null ? mc.getUser().getAccessToken() : null;
    }

    private static UUID currentProfileId() {
        Minecraft mc = Minecraft.getInstance();
        return mc != null && mc.getUser() != null ? mc.getUser().getProfileId() : null;
    }

    public static SculkLinkConfig getConfig() {
        return config;
    }

    public static SignalingClient getSignalingClient() {
        return signalingClient;
    }
}
