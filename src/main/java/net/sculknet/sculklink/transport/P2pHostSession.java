package net.sculknet.sculklink.transport;

import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.util.HttpUtil;
import net.minecraft.world.level.GameType;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.mojang.FriendModels.PresenceStatus;
import net.sculknet.sculklink.mojang.FriendsManager;
import net.sculknet.sculklink.network.LocalTcpBridge;
import net.sculknet.sculklink.network.LocalUdpBridge;
import net.sculknet.sculklink.signaling.P2pSessionCrypto;
import net.sculknet.sculklink.signaling.P2pSignalMessage;
import net.sculknet.sculklink.signaling.SignalingClient;

import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

public final class P2pHostSession {
    private static final int MAX_PENDING_CHALLENGES = 16;

    private final FriendsManager friendsManager;
    private final SignalingClient signalingClient;
    private final UpnpPortMapper upnpPortMapper;
    private final WebRtcPeerManager webRtcPeerManager;
    private final List<LocalTcpBridge> bridges = new CopyOnWriteArrayList<>();
    private final List<LocalUdpBridge> udpBridges = new CopyOnWriteArrayList<>();
    private final Map<String, PendingChallenge> pendingChallenges = new ConcurrentHashMap<>();
    private final Map<String, UUID> acceptedSessions = new ConcurrentHashMap<>();

    public enum MultiplayerScope {
        OFF("menu.multiplayerOptions.network.off", "menu.multiplayerOptions.network.off.tooltip"),
        LAN("menu.multiplayerOptions.network.lan", "menu.multiplayerOptions.network.lan.tooltip"),
        ONLINE("menu.multiplayerOptions.network.online", "menu.multiplayerOptions.network.online.tooltip");

        private final String nameKey;
        private final String tooltipKey;

        MultiplayerScope(String nameKey, String tooltipKey) {
            this.nameKey = nameKey;
            this.tooltipKey = tooltipKey;
        }

        public String nameKey() {
            return nameKey;
        }

        public String tooltipKey() {
            return tooltipKey;
        }
    }

    private volatile MultiplayerScope scope = MultiplayerScope.OFF;
    private volatile boolean hosting;
    private volatile int lanPort = -1;

    public P2pHostSession(
        FriendsManager friendsManager,
        SignalingClient signalingClient,
        UpnpPortMapper upnpPortMapper,
        WebRtcPeerManager webRtcPeerManager
    ) {
        this.friendsManager = friendsManager;
        this.signalingClient = signalingClient;
        this.upnpPortMapper = upnpPortMapper;
        this.webRtcPeerManager = webRtcPeerManager;
        this.signalingClient.addPeerSignalListener(this::onPeerSignal);
    }

    public MultiplayerScope getScope() {
        IntegratedServer server = Minecraft.getInstance().getSingleplayerServer();
        if (server == null) {
            return MultiplayerScope.OFF;
        }
        if (hosting) {
            return MultiplayerScope.ONLINE;
        }
        return server.isPublished() ? MultiplayerScope.LAN : MultiplayerScope.OFF;
    }

    public boolean isHosting() {
        return hosting;
    }

    public int getLanPort() {
        return lanPort;
    }

    public Optional<UpnpPortMapper.Mapping> getDirectMapping() {
        return upnpPortMapper.getActiveMapping();
    }

    public boolean startLanOnly(GameType gameType, boolean allowCommands, int requestedPort) {
        stopHosting();
        Minecraft mc = Minecraft.getInstance();
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return false;
        }
        int port = server.isPublished() ? server.getPort() : (requestedPort > 0 ? requestedPort : HttpUtil.getAvailablePort());
        if (!server.isPublished() && !server.publishServer(gameType, allowCommands, port)) {
            SculkLink.LOGGER.warn("Failed to publish integrated server on port {}", port);
            return false;
        }
        this.lanPort = port;
        this.scope = MultiplayerScope.LAN;
        friendsManager.setLocalStatus(PresenceStatus.PLAYING_OFFLINE);
        return true;
    }

    public boolean startHosting(GameType gameType, boolean allowCommands, boolean useUpnp) {
        return startHosting(gameType, allowCommands, -1, useUpnp);
    }

    public boolean startHosting(GameType gameType, boolean allowCommands, int requestedPort, boolean useUpnp) {
        Minecraft mc = Minecraft.getInstance();
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return false;
        }
        int port = server.isPublished() ? server.getPort() : (requestedPort > 0 ? requestedPort : HttpUtil.getAvailablePort());
        if (!server.isPublished() && !server.publishServer(gameType, allowCommands, port)) {
            SculkLink.LOGGER.warn("Failed to publish integrated server on port {}", port);
            return false;
        }
        this.lanPort = port;
        this.hosting = true;
        this.scope = MultiplayerScope.ONLINE;
        friendsManager.setLocalStatus(PresenceStatus.PLAYING_HOSTED_SERVER);
        signalingClient.acquireRelay("host").thenRun(() -> friendsManager.broadcastHostState(true));

        if (useUpnp) {
            CompletableFuture.runAsync(() -> upnpPortMapper.mapTcpPort(port));
        }
        SculkLink.LOGGER.info("SculkLink hosting active on local port {}", port);
        return true;
    }

    public void stopHosting() {
        if (!hosting && scope == MultiplayerScope.OFF) {
            return;
        }
        hosting = false;
        scope = MultiplayerScope.OFF;
        lanPort = -1;
        pendingChallenges.clear();
        for (String sessionId : acceptedSessions.keySet()) {
            signalingClient.clearSessionKey(sessionId);
        }
        acceptedSessions.clear();
        for (LocalTcpBridge bridge : bridges) {
            bridge.close();
        }
        bridges.clear();
        for (LocalUdpBridge udpBridge : udpBridges) {
            udpBridge.close();
        }
        udpBridges.clear();
        webRtcPeerManager.closeAllPeers();
        CompletableFuture.runAsync(upnpPortMapper::unmapActive);
        Minecraft mc = Minecraft.getInstance();
        friendsManager.broadcastHostState(false);
        signalingClient.releaseRelay("host");
        friendsManager.setLocalStatus(mc.getSingleplayerServer() != null ? PresenceStatus.PLAYING_OFFLINE : PresenceStatus.ONLINE);
        SculkLink.LOGGER.info("SculkLink hosting stopped");
    }

    private void onPeerSignal(UUID fromProfileId, P2pSignalMessage signal) {
        if (!hosting || fromProfileId == null) {
            return;
        }
        if (!friendsManager.isFriend(fromProfileId)) {
            SculkLink.LOGGER.warn("Ignoring P2P signal {} from non-friend {}", signal.type(), fromProfileId);
            return;
        }
        switch (signal.type()) {
            case HOST_QUERY -> signalingClient.sendClientMessage(fromProfileId, P2pSignalMessage.hostOnline());
            case JOIN_REQUEST -> {
                if (signal.sessionId() == null || signal.publicKey() == null) {
                    return;
                }
                UUID hostProfileId = signalingClient.getLocalProfileId();
                String friendName = friendsManager.getFriendName(fromProfileId);
                if (hostProfileId == null || friendName == null) {
                    return;
                }
                Instant now = Instant.now();
                pendingChallenges.entrySet().removeIf(e -> now.isAfter(e.getValue().expiresAt()));
                if (pendingChallenges.size() >= MAX_PENDING_CHALLENGES) {
                    SculkLink.LOGGER.warn("Too many pending P2P challenges; ignoring request from {}", fromProfileId);
                    return;
                }
                try {
                    PublicKey clientPub = P2pSessionCrypto.decodePublicKey(signal.publicKey());
                    KeyPair hostKp = P2pSessionCrypto.generateX25519KeyPair();
                    String hostPubB64 = P2pSessionCrypto.encodePublicKey(hostKp.getPublic());
                    String nonceB64 = P2pSessionCrypto.generateNonceBase64();
                    String serverId = P2pSessionCrypto.computeServerId(
                        signal.sessionId(), nonceB64, hostPubB64, signal.publicKey(), hostProfileId, fromProfileId
                    );
                    byte[] sessionAesKey = P2pSessionCrypto.deriveSessionAesKey(hostKp, clientPub, serverId);
                    pendingChallenges.put(
                        signal.sessionId(),
                        new PendingChallenge(fromProfileId, friendName, serverId, sessionAesKey, now.plusSeconds(30))
                    );
                    SculkLink.LOGGER.info("Issued Mojang auth challenge to friend {} (session {})", friendName, signal.sessionId());
                    signalingClient.sendClientMessage(
                        fromProfileId,
                        P2pSignalMessage.joinChallenge(signal.sessionId(), nonceB64, hostPubB64)
                    );
                } catch (Exception e) {
                    SculkLink.LOGGER.warn("Rejected invalid JOIN_REQUEST from {}: {}", fromProfileId, e.getMessage());
                }
            }
            case JOIN_PROOF -> {
                if (signal.sessionId() == null) {
                    return;
                }
                PendingChallenge challenge = pendingChallenges.remove(signal.sessionId());
                if (challenge == null || !challenge.clientProfileId().equals(fromProfileId) || Instant.now().isAfter(challenge.expiresAt())) {
                    SculkLink.LOGGER.warn("Ignoring expired or mismatched JOIN_PROOF from {}", fromProfileId);
                    return;
                }
                P2pSessionCrypto.verifyMojangHasJoined(
                    signalingClient.getHttpClient(),
                    challenge.friendName(),
                    challenge.clientProfileId(),
                    challenge.serverId()
                ).thenAccept(verified -> {
                    if (!hosting) {
                        return;
                    }
                    if (!verified) {
                        SculkLink.LOGGER.warn("Rejected unverified P2P join proof from {}", challenge.friendName());
                        signalingClient.sendClientMessage(fromProfileId, P2pSignalMessage.joinRejected(signal.sessionId()));
                        return;
                    }
                    SculkLink.LOGGER.info("Verified friend {} via Mojang hasJoined (session {})", challenge.friendName(), signal.sessionId());
                    signalingClient.registerSessionKey(signal.sessionId(), challenge.sessionAesKey());
                    acceptedSessions.put(signal.sessionId(), fromProfileId);
                    signalingClient.sendClientMessage(fromProfileId, P2pSignalMessage.joinAccepted(signal.sessionId(), collectActiveUdpPorts()));
                });
            }
            case OFFER -> {
                UUID expectedProfileId = acceptedSessions.get(signal.sessionId());
                if (!fromProfileId.equals(expectedProfileId)) {
                    SculkLink.LOGGER.warn("Ignoring unaccepted WebRTC offer for session {}", signal.sessionId());
                    return;
                }
                signalingClient.requestTurnAuth()
                    .handle((turnServer, err) -> {
                        if (err != null) {
                            SculkLink.LOGGER.warn("TURN credentials unavailable ({}), proceeding with STUN only", err.getMessage());
                        }
                        return turnServer;
                    })
                    .thenAccept(turnServer -> webRtcPeerManager.acceptClientOfferAsHost(
                        fromProfileId,
                        signal.sessionId(),
                        signal.sdp(),
                        turnServer,
                        signalingClient,
                        channel -> {
                            try {
                                int udpPort = WebRtcPeerManager.parseUdpChannelPort(channel.getLabel());
                                if (udpPort > 0) {
                                    if (!collectActiveUdpPorts().contains(udpPort)) {
                                        SculkLink.LOGGER.debug("Ignoring disallowed UDP bridge port {} from {}", udpPort, fromProfileId);
                                        channel.close();
                                        return;
                                    }
                                    LocalUdpBridge udpBridge = LocalUdpBridge.attachToLocalServer(channel, udpPort);
                                    udpBridges.add(udpBridge);
                                    SculkLink.LOGGER.info("Bridged WebRTC UDP port {} for peer {}", udpPort, fromProfileId);
                                    return;
                                }
                                LocalTcpBridge bridge = LocalTcpBridge.attachToLocalServer(channel, lanPort);
                                bridges.add(bridge);
                                SculkLink.LOGGER.info("Bridged WebRTC peer {} to integrated server port {}", fromProfileId, lanPort);
                            } catch (Exception e) {
                                SculkLink.LOGGER.warn("Failed to bridge WebRTC peer to local server", e);
                                channel.close();
                            }
                        }
                    ));
            }
            case ICE_CANDIDATE -> webRtcPeerManager.handleRemoteIceCandidate(
                signal.sessionId(), signal.candidate(), signal.sdpMid(), signal.sdpMLineIndex()
            );
            default -> {
            }
        }
    }

    private List<Integer> collectActiveUdpPorts() {
        if (!SculkLink.getConfig().enableUdpBridge) {
            return List.of();
        }
        Set<Integer> ports = new LinkedHashSet<>();
        if (lanPort >= 1024 && lanPort <= 65535) {
            ports.add(lanPort);
        }
        for (Integer port : SculkLink.getConfig().udpBridgePorts) {
            if (port != null && port >= 1024 && port <= 65535) {
                ports.add(port);
            }
        }
        int voicechatPort = detectSimpleVoiceChatPort();
        if (voicechatPort >= 1024 && voicechatPort <= 65535) {
            ports.add(voicechatPort);
        }
        return List.copyOf(ports);
    }

    private static int detectSimpleVoiceChatPort() {
        try {
            Class<?> voicechatClass = Class.forName("de.maxhenkel.voicechat.Voicechat");
            Object serverEvents = voicechatClass.getField("SERVER").get(null);
            if (serverEvents == null) {
                return -1;
            }
            Object server = serverEvents.getClass().getMethod("getServer").invoke(serverEvents);
            if (server == null) {
                return -1;
            }
            Object portObj = server.getClass().getMethod("getPort").invoke(server);
            if (portObj instanceof Integer port && port >= 1024 && port <= 65535) {
                return port;
            }
        } catch (ClassNotFoundException e) {
            // Simple Voice Chat is not installed.
        } catch (ReflectiveOperationException e) {
            SculkLink.LOGGER.debug("Could not query Simple Voice Chat server port: {}", e.getMessage());
        }
        return -1;
    }

    private record PendingChallenge(
        UUID clientProfileId,
        String friendName,
        String serverId,
        byte[] sessionAesKey,
        Instant expiresAt
    ) {
    }
}
