package net.sculknet.sculklink.transport;

import dev.onvoid.webrtc.RTCDataChannel;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.util.HttpUtil;
import net.minecraft.world.level.GameType;
import net.sculknet.sculklink.ClientThread;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.api.AccessDecision;
import net.sculknet.sculklink.api.AccessPolicy;
import net.sculknet.sculklink.api.HostGameMode;
import net.sculknet.sculklink.api.HostOptions;
import net.sculknet.sculklink.api.HostStatus;
import net.sculknet.sculklink.api.Registration;
import net.sculknet.sculklink.api.SculkLinkException;
import net.sculknet.sculklink.network.LocalTcpBridge;
import net.sculknet.sculklink.network.LocalUdpBridge;
import net.sculknet.sculklink.signaling.P2pSessionCrypto;
import net.sculknet.sculklink.signaling.P2pSignalMessage;
import net.sculknet.sculklink.signaling.SignalingClient;

import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** Callbacks must check that their session is still active before they change state. */
public final class P2pHostSession {
    private static final int MAX_PENDING_CHALLENGES = 16;

    private final SignalingClient signalingClient;
    private final UpnpPortMapper upnpPortMapper;
    private final WebRtcPeerManager webRtcPeerManager;
    private final ExecutorService upnpExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SculkLink-UPnP");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService eventExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SculkLink-Host-Events");
        t.setDaemon(true);
        return t;
    });
    private final ConcurrentLinkedQueue<QueuedStatus> pendingStatuses = new ConcurrentLinkedQueue<>();
    private final List<StatusListenerEntry> statusListeners = new CopyOnWriteArrayList<>();
    private final List<HostSessionListener> sessionListeners = new CopyOnWriteArrayList<>();
    private final Object lock = new Object();

    private volatile ActiveSession active;
    private HostStatus lastEnqueuedStatus;
    private long statusSequence;
    private long stopGeneration;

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

    /** Called in order on one event thread. Stopped always follows ready for the same session. */
    public interface HostSessionListener {
        void onHostReady(AccessPolicy policy, Consumer<UUID> announcer);

        void onHostStopped(AccessPolicy policy);
    }

    public P2pHostSession(
        SignalingClient signalingClient,
        UpnpPortMapper upnpPortMapper,
        WebRtcPeerManager webRtcPeerManager
    ) {
        this.signalingClient = signalingClient;
        this.upnpPortMapper = upnpPortMapper;
        this.webRtcPeerManager = webRtcPeerManager;
        this.signalingClient.addPeerSignalListener(this::onPeerSignal);
    }

    public void addSessionListener(HostSessionListener listener) {
        sessionListeners.add(Objects.requireNonNull(listener, "listener"));
    }

    public MultiplayerScope getScope() {
        IntegratedServer server = Minecraft.getInstance().getSingleplayerServer();
        if (server == null) {
            return MultiplayerScope.OFF;
        }
        if (active != null) {
            return MultiplayerScope.ONLINE;
        }
        return server.isPublished() ? MultiplayerScope.LAN : MultiplayerScope.OFF;
    }

    public boolean isHosting() {
        return active != null;
    }

    public AccessPolicy activePolicy() {
        ActiveSession session = active;
        return session != null ? session.policy : null;
    }

    public int getLanPort() {
        IntegratedServer server = Minecraft.getInstance().getSingleplayerServer();
        return server != null && server.isPublished() ? server.getPort() : -1;
    }

    public Optional<UpnpPortMapper.Mapping> getDirectMapping() {
        return upnpPortMapper.getActiveMapping();
    }

    public HostStatus hostStatus() {
        Minecraft mc = Minecraft.getInstance();
        IntegratedServer server = mc != null ? mc.getSingleplayerServer() : null;
        boolean published = server != null && server.isPublished();
        int lanPort = published ? server.getPort() : -1;
        ActiveSession session = active;
        if (session == null) {
            return HostStatus.of(HostStatus.OnlineState.OFFLINE, -1, published, lanPort);
        }
        HostStatus.OnlineState state = session.ready ? HostStatus.OnlineState.READY : HostStatus.OnlineState.STARTING;
        return HostStatus.of(state, session.port, published, lanPort);
    }

    /** Client thread only. Stops online hosting first. */
    public boolean startLanOnly(GameType gameType, boolean allowCommands, int requestedPort) {
        stopHosting();
        IntegratedServer server = Minecraft.getInstance().getSingleplayerServer();
        if (server == null) {
            return false;
        }
        int port = server.isPublished() ? server.getPort() : (requestedPort > 0 ? requestedPort : HttpUtil.getAvailablePort());
        if (!server.isPublished() && !server.publishServer(gameType, allowCommands, port)) {
            SculkLink.LOGGER.warn("Failed to publish integrated server on port {}", port);
            return false;
        }
        return true;
    }

    public CompletableFuture<HostStatus> startHosting(HostOptions options, AccessPolicy policy) {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(policy, "accessPolicy");
        CompletableFuture<HostStatus> result = new CompletableFuture<>();
        long generation;
        synchronized (lock) {
            generation = stopGeneration;
        }
        ClientThread.post(() -> startOnClientThread(options, policy, result, generation));
        return result;
    }

    private void startOnClientThread(HostOptions options, AccessPolicy policy, CompletableFuture<HostStatus> result, long generation) {
        if (stoppedSince(generation)) {
            failLater(result, generation, new SculkLinkException(SculkLinkException.Reason.STOPPED, "Online hosting stopped before it started"));
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        String token = signalingClient.getAccessToken();
        if (mc.getUser() == null || signalingClient.getLocalProfileId() == null || token == null || token.isBlank()) {
            failLater(result, generation, new SculkLinkException(SculkLinkException.Reason.NOT_SIGNED_IN, "No signed-in Minecraft account"));
            return;
        }
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            failLater(result, generation, new SculkLinkException(SculkLinkException.Reason.NO_WORLD, "No single-player world is open"));
            return;
        }
        if (active != null) {
            failLater(result, generation, new SculkLinkException(SculkLinkException.Reason.ALREADY_HOSTING, "Online hosting is already starting or active"));
            return;
        }
        int port = server.isPublished() ? server.getPort() : (options.port() > 0 ? options.port() : HttpUtil.getAvailablePort());
        if (!server.isPublished()) {
            GameType gameType = options.gameMode().map(P2pHostSession::toGameType).orElse(server.getDefaultGameType());
            if (!server.publishServer(gameType, options.allowCommands(), port)) {
                SculkLink.LOGGER.warn("Failed to publish integrated server on port {}", port);
                failLater(result, generation, server, new SculkLinkException(SculkLinkException.Reason.PUBLISH_FAILED, "Could not publish the world on port " + port));
                return;
            }
        }
        ActiveSession session = new ActiveSession(UUID.randomUUID().toString(), policy, server, port, result);
        CompletableFuture<Void> relayReady;
        synchronized (lock) {
            if (stopGeneration != generation) {
                failLater(result, generation, new SculkLinkException(SculkLinkException.Reason.STOPPED, "Online hosting stopped before it started"));
                return;
            }
            if (active != null) {
                failLater(result, generation, new SculkLinkException(SculkLinkException.Reason.ALREADY_HOSTING, "Online hosting is already starting or active"));
                return;
            }
            active = session;
            enqueueStatus(HostStatus.of(HostStatus.OnlineState.STARTING, port, true, port));
            // Acquire inside the lock so a stop cannot release the lease first.
            relayReady = signalingClient.acquireRelay(session.relayLease());
        }
        SculkLink.LOGGER.info("SculkLink hosting starting on local port {}", session.port);

        relayReady.whenComplete((ignored, err) -> {
            if (err != null) {
                SculkLink.LOGGER.warn("SculkLink hosting could not reach the relay: {}", err.getMessage());
                endSession(session, new SculkLinkException(SculkLinkException.Reason.SIGNALING_UNAVAILABLE, "Could not reach the SculkLink relay", err));
                return;
            }
            markReady(session);
        });

        if (SculkLink.getConfig().enableUpnp) {
            upnpExecutor.execute(() -> {
                if (active != session) {
                    return;
                }
                upnpPortMapper.mapTcpPort(session.port);
                if (active != session) {
                    upnpPortMapper.unmapActive();
                }
            });
        }
    }

    private boolean stoppedSince(long generation) {
        synchronized (lock) {
            return stopGeneration != generation;
        }
    }

    /** Never completes inside the caller or the lock. A later stop wins with STOPPED. */
    private void failLater(CompletableFuture<HostStatus> result, long generation, SculkLinkException error) {
        failLater(result, generation, null, error);
    }

    private void failLater(CompletableFuture<HostStatus> result, long generation, IntegratedServer server, SculkLinkException error) {
        SculkLinkException chosen;
        synchronized (lock) {
            if (stopGeneration != generation) {
                chosen = new SculkLinkException(SculkLinkException.Reason.STOPPED, "Online hosting stopped before it started");
            } else if (server != null && !server.isRunning()) {
                chosen = new SculkLinkException(SculkLinkException.Reason.STOPPED, "The world closed");
            } else {
                chosen = error;
            }
        }
        ClientThread.post(() -> result.completeExceptionally(chosen));
    }

    private void markReady(ActiveSession session) {
        synchronized (lock) {
            if (!isLive(session) || session.ready) {
                return;
            }
            session.ready = true;
            HostStatus ready = HostStatus.of(HostStatus.OnlineState.READY, session.port, true, session.port);
            enqueueStatus(ready);
            // Under the lock: either READY before a stop, or the stop settles the result as STOPPED.
            ClientThread.post(() -> {
                boolean live;
                synchronized (lock) {
                    if (session.startSettled) {
                        return;
                    }
                    session.startSettled = true;
                    live = isLive(session);
                }
                if (live) {
                    session.startResult.complete(ready);
                } else {
                    session.startResult.completeExceptionally(new SculkLinkException(
                        SculkLinkException.Reason.STOPPED, "Online hosting stopped before it was ready"));
                }
            });
            runOnEventThread(() -> notifySessionListeners(true, session));
        }
        SculkLink.LOGGER.info("SculkLink hosting active on local port {}", session.port);
    }

    /** Drops a late ready event, so an ended session cannot announce a world. */
    private void notifySessionListeners(boolean ready, ActiveSession session) {
        if (ready && !isLive(session)) {
            return;
        }
        AccessPolicy policy = session.policy;
        for (HostSessionListener listener : sessionListeners) {
            try {
                if (ready) {
                    listener.onHostReady(policy, profileId -> sendIfActive(session, profileId, P2pSignalMessage.hostOnline()));
                } else {
                    listener.onHostStopped(policy);
                }
            } catch (RuntimeException e) {
                SculkLink.LOGGER.warn("Host session listener failed", e);
            }
        }
    }

    public void stopHosting() {
        // One step under the lock, so no start can settle as READY in between.
        synchronized (lock) {
            stopGeneration++;
            ActiveSession session = active;
            if (session != null) {
                endSession(session, new SculkLinkException(SculkLinkException.Reason.STOPPED, "Online hosting stopped"));
            }
        }
    }

    private void endSession(ActiveSession session, SculkLinkException startFailure) {
        synchronized (lock) {
            if (active != session) {
                return;
            }
            active = null;
            boolean published = session.server.isPublished();
            enqueueStatus(HostStatus.of(HostStatus.OnlineState.OFFLINE, -1, published, published ? session.server.getPort() : -1));
            if (!session.startSettled) {
                session.startSettled = true;
                // A closed world always reports STOPPED.
                SculkLinkException failure = session.server.isRunning()
                    ? startFailure
                    : new SculkLinkException(SculkLinkException.Reason.STOPPED, "The world closed");
                ClientThread.post(() -> session.startResult.completeExceptionally(failure));
            }
            upnpExecutor.execute(upnpPortMapper::unmapActive);
            session.pendingChallenges.clear();
            List<String> acceptedSessionIds = List.copyOf(session.acceptedSessions.keySet());
            for (String sessionId : acceptedSessionIds) {
                signalingClient.clearSessionKey(sessionId);
            }
            session.acceptedSessions.clear();
            List<LocalTcpBridge> tcpBridges = List.copyOf(session.bridges);
            session.bridges.clear();
            List<LocalUdpBridge> udpBridges = List.copyOf(session.udpBridges);
            session.udpBridges.clear();
            runOnEventThread(() -> notifySessionListeners(false, session));
            runOnEventThread(() -> {
                for (String sessionId : acceptedSessionIds) {
                    webRtcPeerManager.closePeer(sessionId);
                }
                for (LocalTcpBridge bridge : tcpBridges) {
                    bridge.close();
                }
                for (LocalUdpBridge udpBridge : udpBridges) {
                    udpBridge.close();
                }
                SculkLink.LOGGER.info("SculkLink hosting stopped");
            });
        }
        signalingClient.releaseRelay(session.relayLease());
    }

    /** False as soon as the world closes, before the next tick ends the session. */
    private boolean isLive(ActiveSession session) {
        return active == session && session.server.isRunning();
    }

    private void runOnEventThread(Runnable task) {
        try {
            eventExecutor.execute(task);
        } catch (RejectedExecutionException e) {
            task.run();
        }
    }

    /** Session end takes the same lock, so an ended session cannot send. */
    private boolean sendIfActive(ActiveSession session, UUID targetProfileId, P2pSignalMessage message) {
        synchronized (lock) {
            if (!isLive(session)) {
                return false;
            }
            signalingClient.sendClientMessage(targetProfileId, message);
            return true;
        }
    }

    /** Call while holding {@code lock}. */
    private void enqueueStatus(HostStatus status) {
        if (status.equals(lastEnqueuedStatus)) {
            return;
        }
        lastEnqueuedStatus = status;
        pendingStatuses.add(new QueuedStatus(++statusSequence, status));
    }

    public Registration addStatusListener(Consumer<HostStatus> listener) {
        StatusListenerEntry entry = new StatusListenerEntry(Objects.requireNonNull(listener, "listener"));
        synchronized (lock) {
            HostStatus current = hostStatus();
            enqueueStatus(current);
            entry.initial = current;
            entry.afterSequence = statusSequence;
            statusListeners.add(entry);
        }
        return () -> {
            entry.closed = true;
            statusListeners.remove(entry);
        };
    }

    public void tick(Minecraft mc) {
        ActiveSession session = active;
        if (session != null && mc.getSingleplayerServer() != session.server) {
            endSession(session, new SculkLinkException(SculkLinkException.Reason.STOPPED, "The world closed"));
        }
        synchronized (lock) {
            enqueueStatus(hostStatus());
        }
        List<QueuedStatus> queued = new ArrayList<>();
        QueuedStatus next;
        while ((next = pendingStatuses.poll()) != null) {
            queued.add(next);
        }
        for (StatusListenerEntry entry : statusListeners) {
            if (entry.closed) {
                continue;
            }
            if (!entry.initialDelivered) {
                entry.initialDelivered = true;
                deliver(entry, entry.initial);
            }
            for (QueuedStatus item : queued) {
                if (item.sequence() > entry.afterSequence) {
                    deliver(entry, item.status());
                }
            }
        }
    }

    private static void deliver(StatusListenerEntry entry, HostStatus status) {
        if (entry.closed || status.equals(entry.lastDelivered)) {
            return;
        }
        entry.lastDelivered = status;
        try {
            entry.listener.accept(status);
        } catch (RuntimeException e) {
            SculkLink.LOGGER.warn("Host status listener failed", e);
        }
    }

    /** Called on the server thread at login. */
    public boolean allowsLogin(UUID profileId) {
        ActiveSession session = active;
        if (session == null) {
            return true;
        }
        Minecraft mc = Minecraft.getInstance();
        UUID hostId = mc != null && mc.getUser() != null ? mc.getUser().getProfileId() : null;
        if (profileId != null && profileId.equals(hostId)) {
            return true;
        }
        return profileId != null && allowedName(session, profileId) != null;
    }

    public void close() {
        stopHosting();
        upnpExecutor.shutdown();
        eventExecutor.shutdown();
    }

    private void onPeerSignal(UUID fromProfileId, P2pSignalMessage signal) {
        ActiveSession session = active;
        if (session == null || fromProfileId == null || signal == null) {
            return;
        }
        switch (signal.type()) {
            case HOST_QUERY -> {
                if (allowedName(session, fromProfileId) == null) {
                    SculkLink.LOGGER.debug("Ignoring host query from {}: not allowed by the access policy", fromProfileId);
                    return;
                }
                sendIfActive(session, fromProfileId, P2pSignalMessage.hostOnline());
            }
            case JOIN_REQUEST -> handleJoinRequest(session, fromProfileId, signal);
            case JOIN_PROOF -> handleJoinProof(session, fromProfileId, signal);
            case OFFER -> handleOffer(session, fromProfileId, signal);
            case ICE_CANDIDATE -> {
                if (signal.sessionId() != null && fromProfileId.equals(session.acceptedSessions.get(signal.sessionId()))) {
                    webRtcPeerManager.handleRemoteIceCandidate(
                        signal.sessionId(), signal.candidate(), signal.sdpMid(), signal.sdpMLineIndex()
                    );
                }
            }
            default -> {
            }
        }
    }

    private void handleJoinRequest(ActiveSession session, UUID fromProfileId, P2pSignalMessage signal) {
        if (signal.sessionId() == null || signal.publicKey() == null) {
            return;
        }
        String accountName = allowedName(session, fromProfileId);
        if (accountName == null) {
            SculkLink.LOGGER.debug("Ignoring join request from {}: not allowed by the access policy", fromProfileId);
            return;
        }
        UUID hostProfileId = signalingClient.getLocalProfileId();
        if (hostProfileId == null) {
            return;
        }
        Instant now = Instant.now();
        session.pendingChallenges.entrySet().removeIf(e -> now.isAfter(e.getValue().expiresAt()));
        if (session.pendingChallenges.size() >= MAX_PENDING_CHALLENGES) {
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
            session.pendingChallenges.put(
                signal.sessionId(),
                new PendingChallenge(fromProfileId, accountName, serverId, sessionAesKey, now.plusSeconds(30))
            );
            SculkLink.LOGGER.info("Issued Mojang auth challenge to {} (session {})", accountName, signal.sessionId());
            sendIfActive(session, fromProfileId, P2pSignalMessage.joinChallenge(signal.sessionId(), nonceB64, hostPubB64));
        } catch (Exception e) {
            SculkLink.LOGGER.warn("Rejected invalid JOIN_REQUEST from {}: {}", fromProfileId, e.getMessage());
        }
    }

    private void handleJoinProof(ActiveSession session, UUID fromProfileId, P2pSignalMessage signal) {
        String sessionId = signal.sessionId();
        if (sessionId == null) {
            return;
        }
        PendingChallenge challenge = session.pendingChallenges.remove(sessionId);
        if (challenge == null || !challenge.clientProfileId().equals(fromProfileId) || Instant.now().isAfter(challenge.expiresAt())) {
            SculkLink.LOGGER.warn("Ignoring expired or mismatched JOIN_PROOF from {}", fromProfileId);
            return;
        }
        P2pSessionCrypto.verifyMojangHasJoined(
            signalingClient.getHttpClient(),
            challenge.accountName(),
            challenge.clientProfileId(),
            challenge.serverId()
        ).whenComplete((verified, err) -> {
            if (active != session) {
                SculkLink.LOGGER.debug("Ignoring join proof result for an ended hosting session (session {})", sessionId);
                return;
            }
            if (err != null || !Boolean.TRUE.equals(verified)) {
                if (allowedName(session, fromProfileId) == null) {
                    SculkLink.LOGGER.warn("Access for {} was removed during authentication (session {})", challenge.accountName(), sessionId);
                    return;
                }
                SculkLink.LOGGER.warn("Rejected unverified P2P join proof from {}", challenge.accountName());
                sendIfActive(session, fromProfileId, P2pSignalMessage.joinRejected(sessionId));
                return;
            }
            if (allowedName(session, fromProfileId) == null) {
                SculkLink.LOGGER.warn("Access for {} was removed during authentication (session {})", challenge.accountName(), sessionId);
                return;
            }
            List<Integer> udpPorts = collectActiveUdpPorts(session.port);
            synchronized (lock) {
                if (!isLive(session)) {
                    return;
                }
                signalingClient.registerSessionKey(sessionId, challenge.sessionAesKey());
                session.acceptedSessions.put(sessionId, fromProfileId);
                signalingClient.sendClientMessage(fromProfileId, P2pSignalMessage.joinAccepted(sessionId, udpPorts));
            }
            SculkLink.LOGGER.info("Verified {} via Mojang hasJoined (session {})", challenge.accountName(), sessionId);
        });
    }

    private void handleOffer(ActiveSession session, UUID fromProfileId, P2pSignalMessage signal) {
        String sessionId = signal.sessionId();
        if (sessionId == null || !fromProfileId.equals(session.acceptedSessions.get(sessionId))) {
            SculkLink.LOGGER.warn("Ignoring unaccepted WebRTC offer for session {}", sessionId);
            return;
        }
        if (!session.offeredSessions.add(sessionId)) {
            SculkLink.LOGGER.warn("Ignoring repeated WebRTC offer for session {}", sessionId);
            return;
        }
        if (allowedName(session, fromProfileId) == null) {
            SculkLink.LOGGER.warn("Ignoring WebRTC offer from {}: access was removed (session {})", fromProfileId, sessionId);
            session.acceptedSessions.remove(sessionId);
            signalingClient.clearSessionKey(sessionId);
            return;
        }
        signalingClient.requestTurnAuth()
            .handle((turnServer, err) -> {
                if (err != null) {
                    SculkLink.LOGGER.warn("TURN credentials unavailable ({}), proceeding with STUN only", err.getMessage());
                }
                return turnServer;
            })
            .thenAccept(turnServer -> {
                if (active != session) {
                    return;
                }
                webRtcPeerManager.acceptClientOfferAsHost(
                    fromProfileId,
                    sessionId,
                    signal.sdp(),
                    turnServer,
                    signalingClient,
                    channel -> onHostChannel(session, fromProfileId, channel)
                );
                if (active != session) {
                    webRtcPeerManager.closePeer(sessionId);
                }
            });
    }

    private void onHostChannel(ActiveSession session, UUID fromProfileId, RTCDataChannel channel) {
        if (allowedName(session, fromProfileId) == null) {
            SculkLink.LOGGER.debug("Closing WebRTC channel from {}: access removed", fromProfileId);
            channel.close();
            return;
        }
        try {
            int udpPort = WebRtcPeerManager.parseUdpChannelPort(channel.getLabel());
            if (udpPort > 0 && !collectActiveUdpPorts(session.port).contains(udpPort)) {
                SculkLink.LOGGER.debug("Ignoring disallowed UDP bridge port {} from {}", udpPort, fromProfileId);
                channel.close();
                return;
            }
            if (active != session) {
                SculkLink.LOGGER.debug("Closing WebRTC channel from {}: hosting session ended", fromProfileId);
                channel.close();
                return;
            }
            // Forwarding starts only under the lock, which session end also takes.
            LocalUdpBridge udpBridge = udpPort > 0 ? LocalUdpBridge.prepareForLocalServer(channel, udpPort) : null;
            LocalTcpBridge tcpBridge = udpPort > 0 ? null : LocalTcpBridge.prepareForLocalServer(channel, session.port);
            boolean registered;
            synchronized (lock) {
                registered = isLive(session);
                if (registered) {
                    if (udpBridge != null) {
                        session.udpBridges.add(udpBridge);
                        udpBridge.startForwarding();
                    } else {
                        session.bridges.add(tcpBridge);
                        tcpBridge.startForwarding();
                    }
                }
            }
            if (!registered) {
                SculkLink.LOGGER.debug("Closing bridge from {}: hosting session ended", fromProfileId);
                if (udpBridge != null) {
                    udpBridge.close();
                } else {
                    tcpBridge.close();
                }
                return;
            }
            if (udpPort > 0) {
                SculkLink.LOGGER.info("Bridged WebRTC UDP port {} for peer {}", udpPort, fromProfileId);
            } else {
                SculkLink.LOGGER.info("Bridged WebRTC peer {} to integrated server port {}", fromProfileId, session.port);
            }
        } catch (Exception e) {
            SculkLink.LOGGER.warn("Failed to bridge WebRTC peer to local server", e);
            channel.close();
        }
    }

    private static String allowedName(ActiveSession session, UUID profileId) {
        try {
            AccessDecision decision = session.policy.check(profileId);
            if (decision == null || !decision.isAllowed()) {
                return null;
            }
            return decision.accountName().orElse(null);
        } catch (RuntimeException e) {
            SculkLink.LOGGER.warn("Access policy failed for {}; denying", profileId, e);
            return null;
        }
    }

    private static GameType toGameType(HostGameMode mode) {
        return switch (mode) {
            case SURVIVAL -> GameType.SURVIVAL;
            case CREATIVE -> GameType.CREATIVE;
            case ADVENTURE -> GameType.ADVENTURE;
            case SPECTATOR -> GameType.SPECTATOR;
        };
    }

    private static List<Integer> collectActiveUdpPorts(int serverPort) {
        if (!SculkLink.getConfig().enableUdpBridge) {
            return List.of();
        }
        Set<Integer> ports = new LinkedHashSet<>();
        if (serverPort >= 1024 && serverPort <= 65535) {
            ports.add(serverPort);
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

    private static final class ActiveSession {
        final String id;
        final AccessPolicy policy;
        final IntegratedServer server;
        final int port;
        final CompletableFuture<HostStatus> startResult;
        boolean startSettled;
        final Map<String, PendingChallenge> pendingChallenges = new ConcurrentHashMap<>();
        final Map<String, UUID> acceptedSessions = new ConcurrentHashMap<>();
        final Set<String> offeredSessions = ConcurrentHashMap.newKeySet();
        final List<LocalTcpBridge> bridges = new CopyOnWriteArrayList<>();
        final List<LocalUdpBridge> udpBridges = new CopyOnWriteArrayList<>();
        volatile boolean ready;

        ActiveSession(String id, AccessPolicy policy, IntegratedServer server, int port, CompletableFuture<HostStatus> startResult) {
            this.id = id;
            this.policy = policy;
            this.server = server;
            this.port = port;
            this.startResult = startResult;
        }

        String relayLease() {
            return "host-" + id;
        }
    }

    private static final class StatusListenerEntry {
        final Consumer<HostStatus> listener;
        volatile boolean closed;
        HostStatus initial;
        long afterSequence;
        boolean initialDelivered;
        HostStatus lastDelivered;

        StatusListenerEntry(Consumer<HostStatus> listener) {
            this.listener = listener;
        }
    }

    private record QueuedStatus(long sequence, HostStatus status) {
    }

    private record PendingChallenge(
        UUID clientProfileId,
        String accountName,
        String serverId,
        byte[] sessionAesKey,
        Instant expiresAt
    ) {
    }
}
