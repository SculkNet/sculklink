package net.sculknet.sculklink.network;

import dev.onvoid.webrtc.RTCDataChannel;
import net.sculknet.sculklink.ClientThread;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.api.JoinAttempt;
import net.sculknet.sculklink.api.SculkLinkException;
import net.sculknet.sculklink.api.SculkLinkException.Reason;
import net.sculknet.sculklink.signaling.P2pSessionCrypto;
import net.sculknet.sculklink.signaling.P2pSignalMessage;
import net.sculknet.sculklink.signaling.SignalingClient;
import net.sculknet.sculklink.transport.WebRtcPeerManager;

import java.net.InetSocketAddress;
import java.security.KeyPair;
import java.security.PublicKey;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public final class P2pClientConnector implements AutoCloseable {
    private static final long JOIN_TIMEOUT_SECONDS = 25;

    private final SignalingClient signalingClient;
    private final WebRtcPeerManager webRtcPeerManager;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "SculkLink-JoinTimer");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService cleanupExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SculkLink-JoinCleanup");
        t.setDaemon(true);
        return t;
    });
    private final Object lock = new Object();
    private Attempt current;
    private boolean shutdown;

    public P2pClientConnector(SignalingClient signalingClient, WebRtcPeerManager webRtcPeerManager) {
        this.signalingClient = signalingClient;
        this.webRtcPeerManager = webRtcPeerManager;
        this.signalingClient.addPeerSignalListener(this::onPeerSignal);
    }

    public JoinAttempt prepareJoin(UUID hostProfileId) {
        Objects.requireNonNull(hostProfileId, "hostProfileId");
        Attempt attempt = new Attempt(hostProfileId);
        Attempt previous = null;
        boolean rejected;
        synchronized (lock) {
            rejected = shutdown;
            if (!rejected) {
                previous = current;
                current = attempt;
            }
        }
        if (rejected) {
            attempt.end(Reason.SHUTDOWN, "SculkLink shut down", null);
            return attempt;
        }
        if (previous != null) {
            previous.end(Reason.SUPERSEDED, "A newer join attempt replaced this attempt", null);
        }
        attempt.start();
        return attempt;
    }

    @Override
    public void close() {
        Attempt attempt;
        synchronized (lock) {
            shutdown = true;
            attempt = current;
            current = null;
        }
        if (attempt != null) {
            attempt.end(Reason.SHUTDOWN, "SculkLink shut down", null);
        }
        timer.shutdownNow();
    }

    private void onPeerSignal(UUID fromProfileId, P2pSignalMessage signal) {
        if (fromProfileId == null || signal == null || signal.sessionId() == null) {
            return;
        }
        Attempt attempt;
        synchronized (lock) {
            attempt = current;
        }
        if (attempt == null || !attempt.sessionId.equals(signal.sessionId()) || !attempt.hostProfileId.equals(fromProfileId)) {
            return;
        }
        attempt.onSignal(signal);
    }

    private final class Attempt implements JoinAttempt {
        final String sessionId = UUID.randomUUID().toString();
        final UUID hostProfileId;
        final KeyPair keyPair = P2pSessionCrypto.generateX25519KeyPair();
        final String publicKeyB64 = P2pSessionCrypto.encodePublicKey(keyPair.getPublic());
        final CompletableFuture<InetSocketAddress> readyFuture = new CompletableFuture<>();
        final CompletableFuture<Void> closedFuture = new CompletableFuture<>();
        final List<LocalUdpBridge> udpBridges = new CopyOnWriteArrayList<>();

        // Guarded by this attempt's monitor.
        private State state = State.CONNECTING;
        private boolean readySettled;
        private boolean offerStarted;
        private boolean relayHeld;
        private LocalTcpBridge tcpBridge;
        private ScheduledFuture<?> timeout;
        private int creationsInFlight;
        private boolean closedPosted;

        Attempt(UUID hostProfileId) {
            this.hostProfileId = hostProfileId;
        }

        String relayLease() {
            return "join-" + sessionId;
        }

        void start() {
            UUID localProfileId = signalingClient.getLocalProfileId();
            String token = signalingClient.getAccessToken();
            if (localProfileId == null || token == null || token.isBlank()) {
                end(Reason.NOT_SIGNED_IN, "No signed-in Minecraft account", null);
                return;
            }
            CompletableFuture<Void> relayReady;
            synchronized (this) {
                if (state != State.CONNECTING) {
                    return;
                }
                try {
                    timeout = timer.schedule(
                        () -> end(Reason.TIMEOUT, "The host did not answer in time", null),
                        JOIN_TIMEOUT_SECONDS,
                        TimeUnit.SECONDS
                    );
                } catch (RejectedExecutionException e) {
                    relayReady = null;
                    timeout = null;
                }
                if (timeout == null) {
                    relayReady = null;
                } else {
                    // Acquire inside the monitor so end() cannot release the lease first.
                    relayHeld = true;
                    relayReady = signalingClient.acquireRelay(relayLease());
                }
            }
            if (relayReady == null) {
                end(Reason.SHUTDOWN, "SculkLink shut down", null);
                return;
            }
            SculkLink.LOGGER.info("Sending authenticated P2P JOIN_REQUEST to host {} (session {})", hostProfileId, sessionId);
            relayReady
                .thenCompose(v -> isConnecting()
                    ? signalingClient.sendClientMessage(hostProfileId, P2pSignalMessage.joinRequest(sessionId, publicKeyB64))
                    : CompletableFuture.<Void>completedFuture(null))
                .whenComplete((ignored, err) -> {
                    if (err != null) {
                        end(Reason.SIGNALING_UNAVAILABLE, "Could not reach the SculkLink relay", err);
                    }
                });
        }

        synchronized boolean isConnecting() {
            return state == State.CONNECTING;
        }

        void onSignal(P2pSignalMessage signal) {
            switch (signal.type()) {
                case JOIN_CHALLENGE -> onChallenge(signal);
                case JOIN_ACCEPTED -> onAccepted(signal);
                case ANSWER -> {
                    if (isConnecting()) {
                        webRtcPeerManager.handleRemoteAnswer(sessionId, signal.sdp());
                    }
                }
                case ICE_CANDIDATE -> {
                    if (state() != State.CLOSED) {
                        webRtcPeerManager.handleRemoteIceCandidate(
                            sessionId, signal.candidate(), signal.sdpMid(), signal.sdpMLineIndex()
                        );
                    }
                }
                case JOIN_REJECTED -> end(Reason.REJECTED, "Host declined join request", null);
                default -> {
                }
            }
        }

        private void onChallenge(P2pSignalMessage signal) {
            if (!isConnecting() || signal.nonce() == null || signal.publicKey() == null) {
                return;
            }
            UUID myProfileId = signalingClient.getLocalProfileId();
            if (myProfileId == null) {
                end(Reason.NOT_SIGNED_IN, "Missing local Mojang profile ID", null);
                return;
            }
            try {
                PublicKey hostPub = P2pSessionCrypto.decodePublicKey(signal.publicKey());
                String serverId = P2pSessionCrypto.computeServerId(
                    sessionId, signal.nonce(), signal.publicKey(), publicKeyB64, hostProfileId, myProfileId
                );
                byte[] sessionAesKey = P2pSessionCrypto.deriveSessionAesKey(keyPair, hostPub, serverId);
                synchronized (this) {
                    if (state != State.CONNECTING) {
                        return;
                    }
                    signalingClient.registerSessionKey(sessionId, sessionAesKey);
                }
                SculkLink.LOGGER.info("Submitting Mojang session proof for host {} (session {})", hostProfileId, sessionId);
                P2pSessionCrypto.submitMojangJoinProof(
                    signalingClient.getHttpClient(),
                    signalingClient.getAccessToken(),
                    myProfileId,
                    serverId
                ).whenComplete((ignored, err) -> {
                    if (err != null) {
                        end(Reason.AUTH_FAILED, "Mojang session authentication failed", err);
                        return;
                    }
                    if (!isConnecting()) {
                        return;
                    }
                    signalingClient.sendClientMessage(hostProfileId, P2pSignalMessage.joinProof(sessionId))
                        .whenComplete((sent, sendErr) -> {
                            if (sendErr != null) {
                                end(Reason.SIGNALING_UNAVAILABLE, "Could not send the join proof", sendErr);
                            }
                        });
                });
            } catch (Exception e) {
                end(Reason.INTERNAL, "Could not answer the host challenge", e);
            }
        }

        private void onAccepted(P2pSignalMessage signal) {
            synchronized (this) {
                if (state != State.CONNECTING || offerStarted) {
                    return;
                }
                offerStarted = true;
            }
            SculkLink.LOGGER.info("Host {} verified and accepted P2P join (session {}), starting encrypted WebRTC handshake", hostProfileId, sessionId);
            signalingClient.requestTurnAuth()
                .handle((turnServer, err) -> {
                    if (err != null) {
                        SculkLink.LOGGER.warn("TURN credentials unavailable ({}), proceeding with STUN only", err.getMessage());
                    }
                    return turnServer;
                })
                .thenCompose(turnServer -> {
                    if (!beginCreation()) {
                        return CompletableFuture.<RTCDataChannel>completedFuture(null);
                    }
                    List<Integer> udpPorts = List.of();
                    if (SculkLink.getConfig().enableUdpBridge) {
                        Set<Integer> merged = new LinkedHashSet<>(SculkLink.getConfig().udpBridgePorts);
                        if (signal.udpPorts() != null) {
                            merged.addAll(signal.udpPorts());
                        }
                        udpPorts = List.copyOf(merged);
                    }
                    try {
                        CompletableFuture<RTCDataChannel> channelFuture = webRtcPeerManager.createClientOffer(
                            hostProfileId,
                            sessionId,
                            turnServer,
                            signalingClient,
                            udpPorts,
                            this::onUdpChannel
                        );
                        if (!isConnecting()) {
                            webRtcPeerManager.closePeer(sessionId);
                        }
                        return channelFuture;
                    } finally {
                        endCreation();
                    }
                })
                .whenComplete((channel, err) -> {
                    if (err != null) {
                        end(Reason.CONNECTION_FAILED, "The peer-to-peer connection could not open", err);
                        return;
                    }
                    if (channel != null) {
                        onTcpChannel(channel);
                    }
                });
        }

        private void onUdpChannel(Integer udpPort, RTCDataChannel udpChannel) {
            if (!beginCreation()) {
                udpChannel.close();
                return;
            }
            try {
                LocalUdpBridge udpBridge = LocalUdpBridge.listenForLocalClient(udpChannel, udpPort);
                udpBridges.add(udpBridge);
                if (state() == State.CLOSED) {
                    udpBridge.close();
                    return;
                }
                SculkLink.LOGGER.info("WebRTC UDP bridge listening on 127.0.0.1:{}", udpPort);
            } catch (Exception e) {
                SculkLink.LOGGER.warn("Could not bind local UDP bridge port {}: {}", udpPort, e.getMessage());
                udpChannel.close();
            } finally {
                endCreation();
            }
        }

        private void onTcpChannel(RTCDataChannel channel) {
            if (!beginCreation()) {
                channel.close();
                return;
            }
            try {
                openTunnel(channel);
            } finally {
                endCreation();
            }
        }

        private void openTunnel(RTCDataChannel channel) {
            LocalTcpBridge bridge;
            try {
                bridge = LocalTcpBridge.listenForLocalClient(channel);
            } catch (Exception e) {
                channel.close();
                end(Reason.CONNECTION_FAILED, "Could not open the local tunnel", e);
                return;
            }
            InetSocketAddress address = new InetSocketAddress("127.0.0.1", bridge.getLocalPort());
            boolean releaseRelay;
            synchronized (this) {
                if (state != State.CONNECTING) {
                    bridge.close();
                    return;
                }
                state = State.READY;
                tcpBridge = bridge;
                if (timeout != null) {
                    timeout.cancel(false);
                }
                releaseRelay = relayHeld;
                relayHeld = false;
            }
            ClientThread.post(() -> {
                synchronized (this) {
                    if (readySettled) {
                        return;
                    }
                    readySettled = true;
                }
                readyFuture.complete(address);
            });
            if (releaseRelay) {
                signalingClient.releaseRelay(relayLease());
            }
            bridge.setCloseListener(() -> end(Reason.CANCELLED, "The tunnel closed", null));
            SculkLink.LOGGER.info("WebRTC P2P channel open; local tunnel on 127.0.0.1:{}", address.getPort());
        }

        /** Pair every true result with {@link #endCreation()}. */
        private boolean beginCreation() {
            synchronized (this) {
                if (state == State.CLOSED) {
                    return false;
                }
                creationsInFlight++;
                return true;
            }
        }

        private void endCreation() {
            boolean finish;
            synchronized (this) {
                creationsInFlight--;
                finish = state == State.CLOSED && creationsInFlight == 0 && !closedPosted;
                if (finish) {
                    closedPosted = true;
                }
            }
            if (finish) {
                finishClosed();
            }
        }

        private void finishClosed() {
            ClientThread.post(() -> closedFuture.complete(null));
        }

        /** Never blocks. Peer and bridge cleanup runs on the cleanup thread. */
        void end(Reason reason, String message, Throwable cause) {
            boolean releaseRelay;
            LocalTcpBridge bridge;
            synchronized (this) {
                if (state == State.CLOSED) {
                    return;
                }
                state = State.CLOSED;
                // The cleanup counts as a creation, so closed() waits for it.
                creationsInFlight++;
                if (timeout != null) {
                    timeout.cancel(false);
                }
                releaseRelay = relayHeld;
                relayHeld = false;
                bridge = tcpBridge;
                tcpBridge = null;
                if (!readySettled) {
                    readySettled = true;
                    SculkLinkException error = new SculkLinkException(reason, message, cause);
                    ClientThread.post(() -> readyFuture.completeExceptionally(error));
                }
                signalingClient.clearSessionKey(sessionId);
            }
            synchronized (lock) {
                if (current == this) {
                    current = null;
                }
            }
            if (releaseRelay) {
                signalingClient.releaseRelay(relayLease());
            }
            Runnable cleanup = () -> {
                try {
                    webRtcPeerManager.closePeer(sessionId);
                    if (bridge != null) {
                        bridge.close();
                    }
                    for (LocalUdpBridge udpBridge : udpBridges) {
                        udpBridge.close();
                    }
                    udpBridges.clear();
                    SculkLink.LOGGER.info("Join attempt {} ended: {}", sessionId, reason);
                } finally {
                    endCreation();
                }
            };
            try {
                cleanupExecutor.execute(cleanup);
            } catch (RejectedExecutionException e) {
                cleanup.run();
            }
        }

        @Override
        public UUID hostProfileId() {
            return hostProfileId;
        }

        @Override
        public CompletionStage<InetSocketAddress> ready() {
            return readyFuture.minimalCompletionStage();
        }

        @Override
        public CompletionStage<Void> closed() {
            return closedFuture.minimalCompletionStage();
        }

        @Override
        public synchronized State state() {
            return state;
        }

        @Override
        public void close() {
            end(Reason.CANCELLED, "The join attempt was closed", null);
        }
    }
}
