package net.sculknet.sculklink.network;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.signaling.P2pSessionCrypto;
import net.sculknet.sculklink.signaling.P2pSignalMessage;
import net.sculknet.sculklink.signaling.SignalingClient;
import net.sculknet.sculklink.transport.WebRtcPeerManager;

import java.security.KeyPair;
import java.security.PublicKey;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class P2pClientConnector {
    private final SignalingClient signalingClient;
    private final WebRtcPeerManager webRtcPeerManager;

    private volatile PendingJoin pendingJoin;
    private volatile LocalTcpBridge activeBridge;
    private final List<LocalUdpBridge> activeUdpBridges = new CopyOnWriteArrayList<>();

    public P2pClientConnector(SignalingClient signalingClient, WebRtcPeerManager webRtcPeerManager) {
        this.signalingClient = signalingClient;
        this.webRtcPeerManager = webRtcPeerManager;
        this.signalingClient.addPeerSignalListener(this::onPeerSignal);
    }

    public CompletableFuture<String> joinFriend(UUID hostProfileId, String hostName, Screen returnScreen) {
        disconnectActiveBridge();
        if (hostProfileId == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("Host profile ID is missing"));
        }

        String sessionId = UUID.randomUUID().toString();
        KeyPair clientKeyPair = P2pSessionCrypto.generateX25519KeyPair();
        String clientPubB64 = P2pSessionCrypto.encodePublicKey(clientKeyPair.getPublic());
        CompletableFuture<String> statusFuture = new CompletableFuture<>();
        PendingJoin join = new PendingJoin(sessionId, hostProfileId, hostName, clientKeyPair, clientPubB64, returnScreen, statusFuture);
        pendingJoin = join;

        SculkLink.LOGGER.info("Sending authenticated P2P JOIN_REQUEST to {} (profileId {}, session {})", hostName, hostProfileId, sessionId);
        signalingClient.acquireRelay("join-handshake")
            .thenCompose(v -> signalingClient.sendClientMessage(hostProfileId, P2pSignalMessage.joinRequest(sessionId, clientPubB64)))
            .whenComplete((ignored, err) -> {
                if (err != null) {
                    statusFuture.completeExceptionally(err);
                }
            });

        statusFuture.orTimeout(25, TimeUnit.SECONDS).whenComplete((res, err) -> {
            signalingClient.releaseRelay("join-handshake");
            if (err != null && pendingJoin == join) {
                pendingJoin = null;
                signalingClient.clearSessionKey(sessionId);
                webRtcPeerManager.closePeer(sessionId);
            }
        });
        return statusFuture;
    }

    public void disconnectActiveBridge() {
        LocalTcpBridge bridge = activeBridge;
        activeBridge = null;
        if (bridge != null) {
            bridge.close();
        }
        for (LocalUdpBridge udpBridge : activeUdpBridges) {
            udpBridge.close();
        }
        activeUdpBridges.clear();
        PendingJoin join = pendingJoin;
        pendingJoin = null;
        if (join != null) {
            signalingClient.releaseRelay("join-handshake");
            signalingClient.clearSessionKey(join.sessionId());
            webRtcPeerManager.closePeer(join.sessionId());
        }
    }

    private void onPeerSignal(UUID fromProfileId, P2pSignalMessage signal) {
        PendingJoin join = pendingJoin;
        if (join == null || !join.sessionId().equals(signal.sessionId()) || !join.hostProfileId().equals(fromProfileId)) {
            return;
        }
        switch (signal.type()) {
            case JOIN_CHALLENGE -> {
                if (signal.nonce() == null || signal.publicKey() == null) {
                    return;
                }
                UUID myProfileId = signalingClient.getLocalProfileId();
                if (myProfileId == null) {
                    join.statusFuture().completeExceptionally(new IllegalStateException("Missing local Mojang profile ID"));
                    return;
                }
                try {
                    PublicKey hostPub = P2pSessionCrypto.decodePublicKey(signal.publicKey());
                    String serverId = P2pSessionCrypto.computeServerId(
                        join.sessionId(), signal.nonce(), signal.publicKey(), join.clientPubB64(), join.hostProfileId(), myProfileId
                    );
                    byte[] sessionAesKey = P2pSessionCrypto.deriveSessionAesKey(join.clientKeyPair(), hostPub, serverId);
                    signalingClient.registerSessionKey(join.sessionId(), sessionAesKey);

                    SculkLink.LOGGER.info("Submitting Mojang session proof for {} (session {})", join.hostName(), join.sessionId());
                    P2pSessionCrypto.submitMojangJoinProof(
                        signalingClient.getHttpClient(),
                        signalingClient.getAccessToken(),
                        myProfileId,
                        serverId
                    ).thenCompose(v -> signalingClient.sendClientMessage(join.hostProfileId(), P2pSignalMessage.joinProof(join.sessionId())))
                        .exceptionally(err -> {
                            join.statusFuture().completeExceptionally(err);
                            return null;
                        });
                } catch (Exception e) {
                    join.statusFuture().completeExceptionally(e);
                }
            }
            case JOIN_ACCEPTED -> {
                SculkLink.LOGGER.info("Host {} verified & accepted P2P join (session {}), starting encrypted WebRTC handshake", join.hostName(), join.sessionId());
                signalingClient.requestTurnAuth()
                    .handle((turnServer, err) -> {
                        if (err != null) {
                            SculkLink.LOGGER.warn("TURN credentials unavailable ({}), proceeding with STUN only", err.getMessage());
                        }
                        return turnServer;
                    })
                    .thenCompose(turnServer -> {
                        List<Integer> udpPorts = List.of();
                        if (SculkLink.getConfig().enableUdpBridge) {
                            Set<Integer> merged = new LinkedHashSet<>(SculkLink.getConfig().udpBridgePorts);
                            if (signal.udpPorts() != null) {
                                merged.addAll(signal.udpPorts());
                            }
                            udpPorts = List.copyOf(merged);
                        }
                        return webRtcPeerManager.createClientOffer(
                            join.hostProfileId(),
                            join.sessionId(),
                            turnServer,
                            signalingClient,
                            udpPorts,
                            (udpPort, udpChannel) -> {
                                try {
                                    LocalUdpBridge udpBridge = LocalUdpBridge.listenForLocalClient(udpChannel, udpPort);
                                    activeUdpBridges.add(udpBridge);
                                    SculkLink.LOGGER.info("WebRTC UDP bridge listening on 127.0.0.1:{}", udpPort);
                                } catch (Exception e) {
                                    SculkLink.LOGGER.warn("Could not bind local UDP bridge port {}: {}", udpPort, e.getMessage());
                                    udpChannel.close();
                                }
                            }
                        );
                    })
                    .thenAccept(channel -> {
                        if (!join.connected().compareAndSet(false, true)) {
                            channel.close();
                            return;
                        }
                        try {
                            LocalTcpBridge bridge = LocalTcpBridge.listenForLocalClient(channel);
                            activeBridge = bridge;
                            int localPort = bridge.getLocalPort();
                            SculkLink.LOGGER.info("WebRTC P2P channel open; connecting Minecraft via 127.0.0.1:{}", localPort);
                            connectMinecraft(join.returnScreen(), join.hostName(), "127.0.0.1", localPort);
                            join.statusFuture().complete("Connected via P2P");
                        } catch (Exception e) {
                            channel.close();
                            join.statusFuture().completeExceptionally(e);
                        }
                    })
                    .exceptionally(err -> {
                        if (!join.connected().get()) {
                            join.statusFuture().completeExceptionally(err);
                        }
                        return null;
                    });
            }
            case ANSWER -> webRtcPeerManager.handleRemoteAnswer(join.sessionId(), signal.sdp());
            case ICE_CANDIDATE -> webRtcPeerManager.handleRemoteIceCandidate(
                join.sessionId(), signal.candidate(), signal.sdpMid(), signal.sdpMLineIndex()
            );
            case JOIN_REJECTED -> {
                pendingJoin = null;
                join.statusFuture().completeExceptionally(new IllegalStateException("Host declined join request"));
            }
            default -> {
            }
        }
    }

    private static void connectMinecraft(Screen returnScreen, String hostName, String host, int port) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            ServerAddress address = new ServerAddress(host, port);
            ServerData serverData = new ServerData(hostName + "'s World", host + ":" + port, ServerData.Type.OTHER);
            ConnectScreen.startConnecting(returnScreen, mc, address, serverData, false, null);
        });
    }

    private record PendingJoin(
        String sessionId,
        UUID hostProfileId,
        String hostName,
        KeyPair clientKeyPair,
        String clientPubB64,
        Screen returnScreen,
        CompletableFuture<String> statusFuture,
        AtomicBoolean connected
    ) {
        PendingJoin(
            String sessionId,
            UUID hostProfileId,
            String hostName,
            KeyPair clientKeyPair,
            String clientPubB64,
            Screen returnScreen,
            CompletableFuture<String> statusFuture
        ) {
            this(sessionId, hostProfileId, hostName, clientKeyPair, clientPubB64, returnScreen, statusFuture, new AtomicBoolean(false));
        }
    }
}
