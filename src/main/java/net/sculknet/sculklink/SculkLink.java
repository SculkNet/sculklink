package net.sculknet.sculklink;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.sculknet.sculklink.api.AccessPolicy;
import net.sculknet.sculklink.config.SculkLinkConfig;
import net.sculknet.sculklink.mojang.DiscoveryClient;
import net.sculknet.sculklink.mojang.FriendModels.PresenceStatus;
import net.sculknet.sculklink.mojang.FriendsApiClient;
import net.sculknet.sculklink.mojang.FriendsAccessPolicy;
import net.sculknet.sculklink.mojang.FriendsManager;
import net.sculknet.sculklink.network.P2pClientConnector;
import net.sculknet.sculklink.network.HostDiscoveryService;
import net.sculknet.sculklink.signaling.SignalingClient;
import net.sculknet.sculklink.transport.P2pHostSession;
import net.sculknet.sculklink.transport.UpnpPortMapper;
import net.sculknet.sculklink.transport.WebRtcPeerManager;
import net.sculknet.sculklink.ui.FriendsScreen;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.UUID;
import java.util.function.Consumer;

public final class SculkLink {
    public static final String MOD_ID = "sculklink";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    public static final KeyMapping OPEN_FRIENDS_KEY = new KeyMapping(
        "key.sculklink.friends",
        InputConstants.Type.KEYSYM,
        GLFW.GLFW_KEY_O,
        "key.categories.sculklink"
    );

    private static SculkLinkConfig config;
    private static HttpClient httpClient;
    private static DiscoveryClient discoveryClient;
    private static FriendsApiClient friendsApiClient;
    private static SignalingClient signalingClient;
    private static FriendsManager friendsManager;
    private static UpnpPortMapper upnpPortMapper;
    private static WebRtcPeerManager webRtcPeerManager;
    private static P2pHostSession hostSession;
    private static FriendsAccessPolicy friendsAccessPolicy;
    private static P2pClientConnector clientConnector;
    private static HostDiscoveryService hostDiscoveryService;

    private static boolean initialized;
    private static boolean servicesStarted;
    private static int presenceTickCounter;

    private SculkLink() {
    }

    public static synchronized void initialize(Path configDir) {
        if (initialized) {
            return;
        }
        initialized = true;
        LOGGER.info("Initializing SculkLink");

        Path resolvedConfigDir = configDir != null ? configDir : Path.of("config");
        config = SculkLinkConfig.load(resolvedConfigDir);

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
        friendsManager = new FriendsManager(friendsApiClient, signalingClient);
        upnpPortMapper = new UpnpPortMapper(httpClient);
        webRtcPeerManager = new WebRtcPeerManager(httpClient, resolvedConfigDir);
        webRtcPeerManager.preloadAsync();
        friendsAccessPolicy = new FriendsAccessPolicy(friendsManager);
        hostSession = new P2pHostSession(signalingClient, upnpPortMapper, webRtcPeerManager);
        hostSession.addSessionListener(new P2pHostSession.HostSessionListener() {
            @Override
            public void onHostReady(AccessPolicy policy, Consumer<Collection<UUID>> announcer) {
                announcer.accept(friendsManager.announcementTargets(policy));
                friendsManager.setLocalStatus(policy == friendsAccessPolicy
                    ? PresenceStatus.PLAYING_HOSTED_SERVER
                    : PresenceStatus.PLAYING_OFFLINE);
            }

            @Override
            public void onHostStopped(AccessPolicy policy) {
                friendsManager.broadcastHostOffline(policy);
                Minecraft mc = Minecraft.getInstance();
                friendsManager.setLocalStatus(mc != null && mc.getSingleplayerServer() != null
                    ? PresenceStatus.PLAYING_OFFLINE
                    : PresenceStatus.ONLINE);
            }
        });
        clientConnector = new P2pClientConnector(signalingClient, webRtcPeerManager);
        hostDiscoveryService = new HostDiscoveryService(signalingClient);
        ApiAccess.install(new SculkLinkApiImpl(hostSession, clientConnector, hostDiscoveryService));
    }

    public static void onClientTick(Minecraft mc) {
        if (!initialized) {
            initialize(null);
        }
        if (!servicesStarted && mc.getUser() != null) {
            servicesStarted = true;
            friendsManager.start();
        }

        while (OPEN_FRIENDS_KEY.consumeClick()) {
            if (mc.screen == null) {
                FriendsScreen.openOrConfirm(mc, null);
            }
        }

        hostSession.tick(mc);

        if (++presenceTickCounter >= 40) {
            presenceTickCounter = 0;
            friendsManager.setLocalStatus(computeLocalPresence(mc));
        }
    }

    public static void shutdown() {
        if (!initialized) {
            return;
        }
        LOGGER.info("Shutting down SculkLink");
        runQuietly("host session", () -> {
            if (hostSession != null) {
                hostSession.close();
            }
        });
        runQuietly("client bridge", () -> {
            if (clientConnector != null) {
                clientConnector.close();
            }
        });
        runQuietly("host discovery", () -> {
            if (hostDiscoveryService != null) {
                hostDiscoveryService.close();
            }
        });
        closeQuietly("WebRTC manager", webRtcPeerManager);
        closeQuietly("friends manager", friendsManager);
        closeQuietly("signaling client", signalingClient);
    }

    private static void closeQuietly(String label, AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Exception e) {
            LOGGER.debug("Error closing {}: {}", label, e.getMessage());
        }
    }

    private static void runQuietly(String label, Runnable action) {
        try {
            action.run();
        } catch (Exception e) {
            LOGGER.debug("Error stopping {}: {}", label, e.getMessage());
        }
    }

    private static PresenceStatus computeLocalPresence(Minecraft mc) {
        if (hostSession != null && hostSession.isHosting() && hostSession.activePolicy() == friendsAccessPolicy) {
            return PresenceStatus.PLAYING_HOSTED_SERVER;
        }
        if (mc.getSingleplayerServer() != null) {
            return PresenceStatus.PLAYING_OFFLINE;
        }
        if (mc.getCurrentServer() != null) {
            return mc.getCurrentServer().isRealm() ? PresenceStatus.PLAYING_REALMS : PresenceStatus.PLAYING_SERVER;
        }
        return PresenceStatus.ONLINE;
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

    public static FriendsManager getFriendsManager() {
        return friendsManager;
    }



    public static P2pHostSession getHostSession() {
        return hostSession;
    }

    public static FriendsAccessPolicy getFriendsAccessPolicy() {
        return friendsAccessPolicy;
    }


}
