package net.sculknet.sculklink.network;

import dev.onvoid.webrtc.RTCIceServer;
import net.sculknet.sculklink.ClientThread;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.api.JoinAttempt;
import net.sculknet.sculklink.api.SculkLinkException;
import net.sculknet.sculklink.api.SculkLinkException.Reason;
import net.sculknet.sculklink.signaling.Failures;
import net.sculknet.sculklink.signaling.HandshakeCrypto;
import net.sculknet.sculklink.signaling.PeerMessage;
import net.sculknet.sculklink.signaling.ProfileIdentity;
import net.sculknet.sculklink.signaling.SealedPayload;
import net.sculknet.sculklink.signaling.SealedSession;
import net.sculknet.sculklink.signaling.SignalingClient;
import net.sculknet.sculklink.transport.PeerChannel;
import net.sculknet.sculklink.transport.WebRtcPeerManager;

import java.net.InetSocketAddress;
import java.security.KeyPair;
import java.util.List;
import java.util.Objects;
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

/** An attempt acts on only one challenge, one accept, and one answer from its host. */
public final class P2pClientConnector implements AutoCloseable {
    private static final long JOIN_TIMEOUT_SECONDS = 25;
    private static final long TURN_WAIT_SECONDS = 2;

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

    private void onPeerSignal(UUID fromProfileId, PeerMessage message) {
        Attempt attempt;
        synchronized (lock) {
            attempt = current;
        }
        if (attempt == null || !attempt.hostProfileId.equals(fromProfileId)) {
            return;
        }
        if (message instanceof PeerMessage.JoinChallenge challenge && attempt.sessionId.equals(challenge.sid())) {
            attempt.onChallenge(challenge);
        } else if (message instanceof PeerMessage.Sealed sealed && attempt.sessionId.equals(sealed.sid())) {
            attempt.onSealed(sealed);
        }
    }

    private enum Phase {
        AWAIT_CHALLENGE,
        CHECKING_CHALLENGE,
        AWAIT_ACCEPT,
        OFFERING,
        AWAIT_ANSWER,
        ANSWERED
    }

    private final class Attempt implements JoinAttempt {
        final String sessionId = HandshakeCrypto.randomId();
        final UUID hostProfileId;
        final KeyPair ephemeral = HandshakeCrypto.newEphemeral();
        final byte[] nonce = HandshakeCrypto.randomNonce();
        final CompletableFuture<InetSocketAddress> readyFuture = new CompletableFuture<>();
        final CompletableFuture<Void> closedFuture = new CompletableFuture<>();
        final List<LocalUdpBridge> udpBridges = new CopyOnWriteArrayList<>();

        // Guarded by this attempt's monitor.
        private State state = State.CONNECTING;
        private Phase phase = Phase.AWAIT_CHALLENGE;
        private ProfileIdentity.Signer signer;
        private SealedSession sealed;
        private WebRtcPeerManager.Peer peer;
        private boolean readySettled;
        private boolean relayHeld;
        private LocalTcpBridge tcpBridge;
        private ScheduledFuture<?> timeout;
        private CompletableFuture<List<RTCIceServer>> turn;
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
                    turn = signalingClient.requestOptionalTurnAuth();
                }
            }
            if (relayReady == null) {
                end(Reason.SHUTDOWN, "SculkLink shut down", null);
                return;
            }
            SculkLink.LOGGER.info("Sending a join request to host {}", hostProfileId);
            relayReady
                .thenCompose(v -> signalingClient.identity().prepare())
                .thenCompose(identity -> {
                    synchronized (this) {
                        if (state != State.CONNECTING) {
                            return CompletableFuture.<Void>completedFuture(null);
                        }
                        signer = identity;
                    }
                    return signalingClient.sendClientMessage(hostProfileId, new PeerMessage.JoinRequest(
                        sessionId, ephemeral.getPublic().getEncoded(), nonce));
                })
                .whenComplete((ignored, err) -> {
                    if (err != null) {
                        fail(Failures.toApiError(err, Reason.SIGNALING_UNAVAILABLE, "Could not reach the SculkLink relay"));
                    }
                });
        }

        private void fail(SculkLinkException error) {
            end(error.reason(), error.getMessage(), error);
        }

        synchronized boolean isConnecting() {
            return state == State.CONNECTING;
        }

        /** Sends this player's proof only after the host identity is verified. */
        void onChallenge(PeerMessage.JoinChallenge challenge) {
            ProfileIdentity.Signer identity;
            synchronized (this) {
                if (state != State.CONNECTING || phase != Phase.AWAIT_CHALLENGE || signer == null) {
                    return;
                }
                phase = Phase.CHECKING_CHALLENGE;
                identity = signer;
            }
            try {
                byte[] transcript = HandshakeCrypto.transcript(
                    sessionId, identity.profileId(), hostProfileId,
                    ephemeral.getPublic().getEncoded(), nonce, challenge.eph(), challenge.nonce());
                if (!signalingClient.identity().verify(
                    hostProfileId, challenge.cert(), HandshakeCrypto.hostSignedData(transcript), challenge.sig())) {
                    end(Reason.AUTH_FAILED, "The identity of the host could not be verified", null);
                    return;
                }
                SealedSession session = HandshakeCrypto.guestSession(
                    ephemeral.getPrivate(), challenge.eph(), transcript, sessionId, identity.profileId(), hostProfileId);
                synchronized (this) {
                    if (state != State.CONNECTING) {
                        return;
                    }
                    sealed = session;
                    phase = Phase.AWAIT_ACCEPT;
                }
                signalingClient.sendClientMessage(hostProfileId, new PeerMessage.JoinProof(
                    sessionId, identity.certificate(), identity.sign(HandshakeCrypto.guestSignedData(transcript))
                )).whenComplete((sent, err) -> {
                    if (err != null) {
                        fail(Failures.toApiError(err, Reason.SIGNALING_UNAVAILABLE, "Could not send the join proof"));
                    }
                });
            } catch (Exception e) {
                end(Reason.INTERNAL, "Could not answer the host challenge", e);
            }
        }

        void onSealed(PeerMessage.Sealed message) {
            SealedSession session;
            synchronized (this) {
                session = state == State.CLOSED ? null : sealed;
            }
            if (session == null) {
                return;
            }
            SealedPayload payload = session.open(message).orElse(null);
            if (payload instanceof SealedPayload.JoinAccepted accepted) {
                onAccepted(accepted);
            } else if (payload instanceof SealedPayload.Answer answer) {
                onAnswer(answer);
            } else if (payload instanceof SealedPayload.Close) {
                end(Reason.CONNECTION_FAILED, "The host closed the connection", null);
            }
        }

        private void onAccepted(SealedPayload.JoinAccepted accepted) {
            synchronized (this) {
                if (state != State.CONNECTING || phase != Phase.AWAIT_ACCEPT) {
                    return;
                }
                phase = Phase.OFFERING;
            }
            SculkLink.LOGGER.info("Host {} accepted the join, starting the WebRTC connection", hostProfileId);
            List<Integer> udpPorts = SculkLink.getConfig().enableUdpBridge
                ? SculkLink.getConfig().udpBridgePorts.stream()
                    .filter(port -> port != null && SealedPayload.isUdpPort(port) && accepted.udpPorts().contains(port))
                    .distinct()
                    .limit(SealedPayload.MAX_UDP_PORTS)
                    .toList()
                : List.of();
            CompletableFuture<List<RTCIceServer>> pendingTurn;
            synchronized (this) {
                pendingTurn = turn;
            }
            pendingTurn.copy()
                .completeOnTimeout(List.of(), TURN_WAIT_SECONDS, TimeUnit.SECONDS)
                .thenAccept(turnServers -> openConnection(turnServers, udpPorts));
        }

        private void openConnection(List<RTCIceServer> turnServers, List<Integer> udpPorts) {
            if (!beginCreation()) {
                return;
            }
            WebRtcPeerManager.Peer created = null;
            try {
                created = webRtcPeerManager.offer(turnServers, udpPorts, new WebRtcPeerManager.PeerEvents() {
                    @Override
                    public void onChannelOpen(int udpPort, PeerChannel channel) {
                        if (udpPort == WebRtcPeerManager.GAME_CHANNEL) {
                            onTcpChannel(channel);
                        } else {
                            onUdpChannel(udpPort, channel);
                        }
                    }

                    @Override
                    public void onFailed() {
                        if (state() == State.READY) {
                            end(Reason.CANCELLED, "The tunnel closed", null);
                        } else {
                            end(Reason.CONNECTION_FAILED, "The peer-to-peer connection could not open", null);
                        }
                    }
                });
                boolean live;
                synchronized (this) {
                    live = state != State.CLOSED;
                    if (live) {
                        peer = created;
                    }
                }
                if (!live) {
                    created.close();
                    return;
                }
                WebRtcPeerManager.Peer connection = created;
                connection.localDescription().whenComplete((sdp, err) -> {
                    if (err != null) {
                        end(Reason.CONNECTION_FAILED, "The peer-to-peer connection could not open", err);
                        return;
                    }
                    sendOffer(sdp);
                });
            } catch (RuntimeException e) {
                end(Reason.CONNECTION_FAILED, "The peer-to-peer connection could not open", e);
            } finally {
                endCreation();
            }
        }

        private void sendOffer(String sdp) {
            SealedSession session;
            synchronized (this) {
                if (state != State.CONNECTING || phase != Phase.OFFERING) {
                    return;
                }
                phase = Phase.AWAIT_ANSWER;
                session = sealed;
            }
            PeerMessage offer;
            try {
                offer = session.seal(new SealedPayload.Offer(sdp));
            } catch (IllegalArgumentException e) {
                end(Reason.CONNECTION_FAILED, "The connection offer does not fit in a signaling message", e);
                return;
            }
            signalingClient.sendClientMessage(hostProfileId, offer).whenComplete((sent, err) -> {
                if (err != null) {
                    fail(Failures.toApiError(err, Reason.SIGNALING_UNAVAILABLE, "Could not send the connection offer"));
                }
            });
        }

        private void onAnswer(SealedPayload.Answer answer) {
            WebRtcPeerManager.Peer connection;
            synchronized (this) {
                if (state == State.CLOSED || phase != Phase.AWAIT_ANSWER) {
                    return;
                }
                phase = Phase.ANSWERED;
                connection = peer;
            }
            try {
                connection.applyAnswer(answer.sdp());
            } catch (RuntimeException e) {
                end(Reason.CONNECTION_FAILED, "The peer-to-peer connection could not open", e);
            }
        }

        private void onUdpChannel(int udpPort, PeerChannel udpChannel) {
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

        private void onTcpChannel(PeerChannel channel) {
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

        private void openTunnel(PeerChannel channel) {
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
            WebRtcPeerManager.Peer connection;
            PeerMessage close = null;
            synchronized (this) {
                if (state == State.CLOSED) {
                    return;
                }
                // Tell the host to free the session when the tunnel never opened.
                boolean accepted = phase == Phase.OFFERING || phase == Phase.AWAIT_ANSWER || phase == Phase.ANSWERED;
                if (state == State.CONNECTING && accepted && reason != Reason.SHUTDOWN) {
                    close = sealed.seal(new SealedPayload.Close());
                }
                state = State.CLOSED;
                connection = peer;
                peer = null;
                sealed = null;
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
            }
            synchronized (lock) {
                if (current == this) {
                    current = null;
                }
            }
            if (releaseRelay) {
                signalingClient.releaseRelay(relayLease());
            }
            if (close != null) {
                signalingClient.sendClientMessage(hostProfileId, close);
            }
            Runnable cleanup = () -> {
                try {
                    if (connection != null) {
                        connection.close();
                    }
                    if (bridge != null) {
                        bridge.close();
                    }
                    for (LocalUdpBridge udpBridge : udpBridges) {
                        udpBridge.close();
                    }
                    udpBridges.clear();
                    SculkLink.LOGGER.info("Join attempt to {} ended: {}", hostProfileId, reason);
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
