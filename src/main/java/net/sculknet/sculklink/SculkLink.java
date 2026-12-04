package net.sculknet.sculklink;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.sculknet.sculklink.config.SculkLinkConfig;
import net.sculknet.sculklink.mojang.DiscoveryClient;
import net.sculknet.sculklink.mojang.FriendModels.PresenceStatus;
import net.sculknet.sculklink.mojang.FriendsApiClient;
import net.sculknet.sculklink.mojang.FriendsManager;
import net.sculknet.sculklink.network.P2pClientConnector;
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
import java.util.UUID;

public final class SculkLink {
    public static final String MOD_ID = "sculklink";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static SculkLinkConfig config;
    private static HttpClient httpClient;
    private static DiscoveryClient discoveryClient;
    private static FriendsApiClient friendsApiClient;
    private static SignalingClient signalingClient;
    private static FriendsManager friendsManager;
    private static UpnpPortMapper upnpPortMapper;
    private static WebRtcPeerManager webRtcPeerManager;
    private static P2pHostSession hostSession;
    private static P2pClientConnector clientConnector;

    private static boolean initialized;
    private static boolean servicesStarted;
    private static boolean friendsKeyWasDown;
    private static int presenceTickCounter;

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
        friendsManager = new FriendsManager(friendsApiClient, signalingClient);
        upnpPortMapper = new UpnpPortMapper(httpClient);
        webRtcPeerManager = new WebRtcPeerManager(httpClient);
        webRtcPeerManager.preloadAsync();
        hostSession = new P2pHostSession(friendsManager, signalingClient, upnpPortMapper, webRtcPeerManager);
        clientConnector = new P2pClientConnector(signalingClient, webRtcPeerManager);
    }

    public static void onClientTick(Minecraft mc) {
        if (!initialized) {
            initialize();
        }
        if (!servicesStarted && mc.getUser() != null) {
            servicesStarted = true;
            friendsManager.start();
        }

        // Handle O keybind to open FriendsScreen when in-game with no screen open.
        if (mc.screen == null && mc.getWindow() != null) {
            boolean down = InputConstants.isKeyDown(mc.getWindow().getWindow(), GLFW.GLFW_KEY_O);
            if (down && !friendsKeyWasDown) {
                FriendsScreen.openOrConfirm(mc, null);
            }
            friendsKeyWasDown = down;
        } else {
            friendsKeyWasDown = false;
        }

        // Stop hosting cleanly if player left the singleplayer world.
        if (hostSession.isHosting() && mc.getSingleplayerServer() == null) {
            hostSession.stopHosting();
        }

        // Periodically sync local presence with current game state.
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
        try {
            if (hostSession != null) {
                hostSession.stopHosting();
            }
        } catch (Exception ignored) {
        }
        try {
            if (clientConnector != null) {
                clientConnector.disconnectActiveBridge();
            }
        } catch (Exception ignored) {
        }
        try {
            if (webRtcPeerManager != null) {
                webRtcPeerManager.close();
            }
        } catch (Exception ignored) {
        }
        try {
            if (friendsManager != null) {
                friendsManager.close();
            }
        } catch (Exception ignored) {
        }
        try {
            if (signalingClient != null) {
                signalingClient.close();
            }
        } catch (Exception ignored) {
        }
    }

    private static PresenceStatus computeLocalPresence(Minecraft mc) {
        if (hostSession != null && hostSession.isHosting()) {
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

    public static SignalingClient getSignalingClient() {
        return signalingClient;
    }

    public static P2pHostSession getHostSession() {
        return hostSession;
    }

    public static P2pClientConnector getClientConnector() {
        return clientConnector;
    }
}
