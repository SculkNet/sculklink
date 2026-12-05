package net.sculknet.sculklink.transport;

import dev.onvoid.webrtc.RTCIceServer;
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
import net.sculknet.sculklink.signaling.Failures;
import net.sculknet.sculklink.signaling.HandshakeCrypto;
import net.sculknet.sculklink.signaling.PeerMessage;
import net.sculknet.sculklink.signaling.ProfileIdentity;
import net.sculknet.sculklink.signaling.SealedPayload;
import net.sculknet.sculklink.signaling.SealedSession;
import net.sculknet.sculklink.signaling.SignalingClient;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Callbacks must check that their session is still active before they change state. */
public final class P2pHostSession {
    // Pending: challenges that wait for a proof, and proofs in check.
    private static final int MAX_PENDING_PER_PROFILE = 2;
    private static final int MAX_PENDING = 16;
    private static final int MAX_ACCEPTED_PER_PROFILE = 2;
    private static final int MAX_ACCEPTED = 8;
    private static final int MAX_REMEMBERED_SIDS = 4096;
    private static final long PROOF_TIMEOUT_SECONDS = 30;
    private static final long OFFER_TIMEOUT_SECONDS = 30;
    private static final long CONNECT_TIMEOUT_SECONDS = 60;
    private static final long DRAIN_SECONDS = 1;
    private static final long TURN_WAIT_SECONDS = 2;
    private static final long UPNP_RENEW_SECONDS = UpnpPortMapper.LEASE_SECONDS / 2;
    private static final String GAME_CLOSED = "the game connection closed";

    private final SignalingClient signalingClient;
    private final UpnpPortMapper upnpPortMapper;
    private final WebRtcPeerManager webRtcPeerManager;
    private final ScheduledExecutorService upnpExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "SculkLink-UPnP");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService eventExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SculkLink-Host-Events");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService deadlineTimer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "SculkLink-Host-Deadlines");
        t.setDaemon(true);
        return t;
    });
    // Local port of each game bridge connection to the profile that authenticated on it.
    private final Map<Integer, UUID> bridgeLogins = new ConcurrentHashMap<>();
    private final OnlineListener onlineListener = new OnlineListener();
    private final ConcurrentLinkedQueue<QueuedStatus> pendingStatuses = new ConcurrentLinkedQueue<>();
    private final List<StatusListenerEntry> statusListeners = new CopyOnWriteArrayList<>();
    private final List<HostSessionListener> sessionListeners = new CopyOnWriteArrayList<>();
    private final Object lock = new Object();

    private volatile ActiveSession active;
    private HostStatus lastEnqueuedStatus;
    private long statusSequence;
    private long stopGeneration;

    /** Called in order on one event thread. Stopped always follows ready for the same session. */
    public interface HostSessionListener {
        void onHostReady(AccessPolicy policy, Consumer<Collection<UUID>> announcer);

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

    public boolean isHosting() {
        return active != null;
    }

    public AccessPolicy activePolicy() {
        ActiveSession session = active;
        return session != null ? session.policy : null;
    }

    public HostStatus hostStatus() {
        Minecraft mc = Minecraft.getInstance();
        IntegratedServer server = mc != null ? mc.getSingleplayerServer() : null;
        ActiveSession session = active;
        // A listener of ended hosting does not count, even before it closes.
        boolean published = server != null && server.isPublished()
            && (session != null || !onlineListener.isOnlineOnly(server));
        int lanPort = published ? server.getPort() : -1;
        if (session == null) {
            return HostStatus.of(HostStatus.OnlineState.OFFLINE, -1, published, lanPort);
        }
        HostStatus.OnlineState state = session.ready ? HostStatus.OnlineState.READY : HostStatus.OnlineState.STARTING;
        return HostStatus.of(state, session.port, published, lanPort);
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
        // Check the identity first, so an account that cannot host does not publish the world.
        signalingClient.identity().prepare().whenComplete((signer, err) -> ClientThread.post(() -> {
            if (err != null) {
                failLater(result, generation, server, Failures.toApiError(
                    err, SculkLinkException.Reason.NOT_SIGNED_IN, "Could not load the Mojang profile key"));
                return;
            }
            publishAndStart(options, policy, result, generation, server);
        }));
    }

    private void publishAndStart(
        HostOptions options, AccessPolicy policy, CompletableFuture<HostStatus> result, long generation, IntegratedServer server
    ) {
        if (stoppedSince(generation) || Minecraft.getInstance().getSingleplayerServer() != server) {
            failLater(result, generation, new SculkLinkException(SculkLinkException.Reason.STOPPED, "The world closed"));
            return;
        }
        if (active != null) {
            failLater(result, generation, new SculkLinkException(SculkLinkException.Reason.ALREADY_HOSTING, "Online hosting is already starting or active"));
            return;
        }
        int port = server.isPublished() ? server.getPort() : (options.port() > 0 ? options.port() : HttpUtil.getAvailablePort());
        if (!server.isPublished()) {
            GameType gameType = options.gameMode().map(P2pHostSession::toGameType).orElse(server.getDefaultGameType());
            if (!onlineListener.open(server, gameType, options.allowCommands(), port)) {
                SculkLink.LOGGER.warn("Failed to publish integrated server on port {}", port);
                failLater(result, generation, server, new SculkLinkException(SculkLinkException.Reason.PUBLISH_FAILED, "Could not publish the world on port " + port));
                return;
            }
        }
        ActiveSession session = new ActiveSession(UUID.randomUUID().toString(), policy, server, port, result);
        CompletableFuture<Void> relayReady = null;
        synchronized (lock) {
            if (stopGeneration != generation) {
                failLater(result, generation, new SculkLinkException(SculkLinkException.Reason.STOPPED, "Online hosting stopped before it started"));
            } else if (active != null) {
                failLater(result, generation, new SculkLinkException(SculkLinkException.Reason.ALREADY_HOSTING, "Online hosting is already starting or active"));
            } else {
                active = session;
                enqueueStatus(HostStatus.of(HostStatus.OnlineState.STARTING, port, true, port));
                // Acquire inside the lock so a stop cannot release the lease first.
                relayReady = signalingClient.acquireRelay(session.relayLease());
            }
        }
        if (relayReady == null) {
            releaseListener(server);
            return;
        }
        SculkLink.LOGGER.info("SculkLink hosting starting on local port {}", session.port);

        relayReady.whenComplete((ignored, err) -> {
            if (err != null) {
                SculkLink.LOGGER.warn("SculkLink hosting could not reach the relay: {}", err.getMessage());
                endSession(session, Failures.toApiError(
                    err, SculkLinkException.Reason.SIGNALING_UNAVAILABLE, "Could not reach the SculkLink relay"));
                return;
            }
            markReady(session);
        });

        if (SculkLink.getConfig().enableUpnp) {
            startUpnp(session);
        }
    }

    // Session end takes the same lock, so it cannot run between the check and the schedule.
    private void startUpnp(ActiveSession session) {
        synchronized (lock) {
            if (active != session) {
                return;
            }
            upnpExecutor.execute(() -> {
                if (active != session) {
                    return;
                }
                upnpPortMapper.mapTcpPort(session.port);
                if (active != session) {
                    upnpPortMapper.unmapActive();
                }
            });
            session.upnpRenewal = upnpExecutor.scheduleWithFixedDelay(() -> {
                if (active == session) {
                    upnpPortMapper.renewActive();
                }
            }, UPNP_RENEW_SECONDS, UPNP_RENEW_SECONDS, TimeUnit.SECONDS);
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
                    listener.onHostReady(policy, profileIds -> sendIfActive(session, profileIds, new PeerMessage.HostOnline(null)));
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
            boolean closeListener = onlineListener.isOnlineOnly(session.server) && session.server.isRunning();
            boolean published = session.server.isPublished() && !closeListener;
            if (closeListener) {
                ClientThread.post(() -> releaseListener(session.server));
            }
            enqueueStatus(HostStatus.of(HostStatus.OnlineState.OFFLINE, -1, published, published ? session.server.getPort() : -1));
            if (!session.startSettled) {
                session.startSettled = true;
                // A closed world always reports STOPPED.
                SculkLinkException failure = session.server.isRunning()
                    ? startFailure
                    : new SculkLinkException(SculkLinkException.Reason.STOPPED, "The world closed");
                ClientThread.post(() -> session.startResult.completeExceptionally(failure));
            }
            if (session.upnpRenewal != null) {
                session.upnpRenewal.cancel(false);
            }
            upnpExecutor.execute(upnpPortMapper::unmapActive);
            runOnEventThread(() -> notifySessionListeners(false, session));
            for (HostPeer peer : List.copyOf(session.peers.values())) {
                dropPeer(session, peer, "hosting stopped");
            }
            runOnEventThread(() -> SculkLink.LOGGER.info("SculkLink hosting stopped"));
        }
        signalingClient.releaseRelay(session.relayLease());
    }

    private void releaseListener(IntegratedServer server) {
        ActiveSession current = active;
        if ((current == null || current.server != server) && server.isRunning()) {
            onlineListener.close(server);
        }
    }

    public void onWorldPublished(IntegratedServer server) {
        onlineListener.onPublished(server);
    }

    public void keepOpenForLan(IntegratedServer server) {
        onlineListener.keepForLan(server);
    }

    public boolean isOpenToLan(IntegratedServer server) {
        return server.isPublished() && !onlineListener.isOnlineOnly(server);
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
    private void sendIfActive(ActiveSession session, Collection<UUID> targets, PeerMessage message) {
        synchronized (lock) {
            if (isLive(session)) {
                signalingClient.sendClientMessage(targets, message).whenComplete((sent, err) -> {
                    if (err != null) {
                        SculkLink.LOGGER.warn("Could not send a signaling message: {}", err.getMessage());
                    }
                });
            }
        }
    }

    private void sendIfActive(ActiveSession session, UUID target, PeerMessage message) {
        sendIfActive(session, List.of(target), message);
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
        onlineListener.forgetUnless(mc.getSingleplayerServer());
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

    /**
     * Server thread. A bridge connection can use only the profile that authenticated on it. Under
     * online hosting, other connections must be the host, or pass the policy on a user's LAN.
     */
    public boolean allowsLogin(SocketAddress address, UUID profileId) {
        ActiveSession session = active;
        UUID bridged = bridgeProfile(address);
        boolean restricted = onlineListener.restrictsLogins();
        if (bridged == null && session == null && !restricted) {
            return true;
        }
        if (profileId == null) {
            return false;
        }
        if (bridged != null) {
            return session != null && bridged.equals(profileId) && allowedName(session, profileId) != null;
        }
        Minecraft mc = Minecraft.getInstance();
        UUID hostId = mc != null && mc.getUser() != null ? mc.getUser().getProfileId() : null;
        if (profileId.equals(hostId)) {
            return true;
        }
        return !restricted && session != null && allowedName(session, profileId) != null;
    }

    public boolean refusesDirectConnections(SocketAddress address) {
        return bridgeProfile(address) == null && onlineListener.restrictsLogins();
    }

    // Bridges connect from 127.0.0.1. The same port on another address is not a bridge.
    private UUID bridgeProfile(SocketAddress address) {
        if (address instanceof InetSocketAddress socket && socket.getAddress() != null
            && "127.0.0.1".equals(socket.getAddress().getHostAddress())) {
            return bridgeLogins.get(socket.getPort());
        }
        return null;
    }

    public void close() {
        stopHosting();
        upnpExecutor.shutdown();
        eventExecutor.shutdown();
        deadlineTimer.shutdownNow();
    }

    private void onPeerSignal(UUID fromProfileId, PeerMessage message) {
        ActiveSession session = active;
        if (session == null) {
            return;
        }
        if (message instanceof PeerMessage.HostQuery query) {
            if (allowedName(session, fromProfileId) == null) {
                SculkLink.LOGGER.debug("Ignoring host query from {}: not allowed by the access policy", fromProfileId);
                return;
            }
            sendIfActive(session, fromProfileId, new PeerMessage.HostOnline(query.qid()));
        } else if (message instanceof PeerMessage.JoinRequest request) {
            handleJoinRequest(session, fromProfileId, request);
        } else if (message instanceof PeerMessage.JoinProof proof) {
            handleJoinProof(session, fromProfileId, proof);
        } else if (message instanceof PeerMessage.Sealed sealed) {
            handleSealed(session, fromProfileId, sealed);
        }
    }

    private void handleJoinRequest(ActiveSession session, UUID fromProfileId, PeerMessage.JoinRequest request) {
        String accountName = allowedName(session, fromProfileId);
        if (accountName == null) {
            SculkLink.LOGGER.debug("Ignoring join request from {}: not allowed by the access policy", fromProfileId);
            return;
        }
        HostPeer peer = new HostPeer(new PeerKey(fromProfileId, request.sid()), accountName);
        synchronized (lock) {
            if (!isLive(session) || session.usedSids.contains(request.sid()) || session.sidInUse(request.sid())) {
                return;
            }
            if (session.count(null, true) >= MAX_PENDING || session.count(fromProfileId, true) >= MAX_PENDING_PER_PROFILE) {
                SculkLink.LOGGER.warn("Too many pending P2P handshakes; ignoring request from {}", fromProfileId);
                return;
            }
            session.rememberSid(request.sid());
            session.peers.put(peer.key, peer);
            setDeadline(session, peer, PROOF_TIMEOUT_SECONDS);
        }
        signalingClient.identity().prepare().whenComplete((signer, err) -> {
            if (err != null) {
                SculkLink.LOGGER.warn("Cannot answer a join request: {}", err.getMessage());
                dropPeer(session, peer, "no profile key");
                return;
            }
            sendChallenge(session, peer, request, signer);
        });
    }

    private void sendChallenge(
        ActiveSession session, HostPeer peer, PeerMessage.JoinRequest request, ProfileIdentity.Signer signer
    ) {
        try {
            KeyPair ephemeral = HandshakeCrypto.newEphemeral();
            byte[] hostEph = ephemeral.getPublic().getEncoded();
            byte[] hostNonce = HandshakeCrypto.randomNonce();
            byte[] transcript = HandshakeCrypto.transcript(
                request.sid(), peer.key.profileId(), signer.profileId(),
                request.eph(), request.nonce(), hostEph, hostNonce);
            SealedSession sealed = HandshakeCrypto.hostSession(
                ephemeral.getPrivate(), request.eph(), transcript, request.sid(), signer.profileId(), peer.key.profileId());
            PeerMessage challenge = new PeerMessage.JoinChallenge(
                request.sid(), hostEph, hostNonce, signer.certificate(),
                signer.sign(HandshakeCrypto.hostSignedData(transcript)));
            synchronized (lock) {
                if (!isLive(session) || peer.phase != Phase.CHALLENGED || peer.sealed != null) {
                    return;
                }
                peer.transcript = transcript;
                peer.sealed = sealed;
                sendIfActive(session, peer.key.profileId(), challenge);
            }
            SculkLink.LOGGER.info("Sent a join challenge to {}", peer.accountName);
        } catch (Exception e) {
            SculkLink.LOGGER.warn("Rejected invalid join request from {}: {}", peer.accountName, e.getMessage());
            dropPeer(session, peer, "invalid join request");
        }
    }

    private void handleJoinProof(ActiveSession session, UUID fromProfileId, PeerMessage.JoinProof proof) {
        HostPeer peer;
        byte[] transcript;
        synchronized (lock) {
            peer = session.peers.get(new PeerKey(fromProfileId, proof.sid()));
            if (peer == null || peer.phase != Phase.CHALLENGED || peer.transcript == null) {
                return;
            }
            // VERIFYING still counts as pending, and only one proof per session is checked.
            peer.phase = Phase.VERIFYING;
            transcript = peer.transcript;
        }
        if (allowedName(session, fromProfileId) == null) {
            dropPeer(session, peer, "access removed");
            return;
        }
        if (!signalingClient.identity().verify(
            fromProfileId, proof.cert(), HandshakeCrypto.guestSignedData(transcript), proof.sig())) {
            SculkLink.LOGGER.warn("Rejected an unverified join proof from {}", peer.accountName);
            dropPeer(session, peer, "invalid proof");
            return;
        }
        List<Integer> udpPorts = collectActiveUdpPorts(session.port);
        if (allowedName(session, fromProfileId) == null) {
            dropPeer(session, peer, "access removed");
            return;
        }
        synchronized (lock) {
            if (!isLive(session) || peer.phase != Phase.VERIFYING) {
                return;
            }
            if (session.count(null, false) >= MAX_ACCEPTED || session.count(fromProfileId, false) >= MAX_ACCEPTED_PER_PROFILE) {
                SculkLink.LOGGER.warn("Too many accepted P2P sessions; ignoring {}", peer.accountName);
                dropPeer(session, peer, "session limit");
                return;
            }
            peer.phase = Phase.ACCEPTED;
            peer.udpPorts = udpPorts;
            peer.turn = signalingClient.requestOptionalTurnAuth();
            setDeadline(session, peer, OFFER_TIMEOUT_SECONDS);
            sendIfActive(session, fromProfileId, peer.sealed.seal(new SealedPayload.JoinAccepted(udpPorts)));
        }
        SculkLink.LOGGER.info("Verified the Mojang profile of {}", peer.accountName);
    }

    private void handleSealed(ActiveSession session, UUID fromProfileId, PeerMessage.Sealed message) {
        HostPeer peer;
        SealedSession sealed;
        synchronized (lock) {
            peer = session.peers.get(new PeerKey(fromProfileId, message.sid()));
            // Sealed messages count only after the guest proved its identity.
            if (peer == null || peer.phase == Phase.CHALLENGED || peer.phase == Phase.VERIFYING) {
                return;
            }
            sealed = peer.sealed;
        }
        if (sealed == null) {
            return;
        }
        SealedPayload payload = sealed.open(message).orElse(null);
        if (payload instanceof SealedPayload.Offer offer) {
            handleOffer(session, peer, offer.sdp());
        } else if (payload instanceof SealedPayload.Close) {
            dropPeer(session, peer, "closed by the guest");
        }
    }

    private void handleOffer(ActiveSession session, HostPeer peer, String offerSdp) {
        synchronized (lock) {
            if (peer.phase != Phase.ACCEPTED) {
                SculkLink.LOGGER.warn("Ignoring a repeated WebRTC offer from {}", peer.accountName);
                return;
            }
            peer.phase = Phase.NEGOTIATING;
            setDeadline(session, peer, CONNECT_TIMEOUT_SECONDS);
        }
        if (allowedName(session, peer.key.profileId()) == null) {
            dropPeer(session, peer, "access removed");
            return;
        }
        // Set under the same lock before the phase became ACCEPTED.
        peer.turn.copy()
            .completeOnTimeout(null, TURN_WAIT_SECONDS, TimeUnit.SECONDS)
            .thenAccept(turnServer -> openConnection(session, peer, offerSdp, turnServer));
    }

    private void openConnection(ActiveSession session, HostPeer peer, String offerSdp, RTCIceServer turnServer) {
        List<Integer> udpPorts;
        synchronized (lock) {
            if (peer.phase != Phase.NEGOTIATING) {
                return;
            }
            udpPorts = peer.udpPorts;
        }
        WebRtcPeerManager.Peer connection;
        try {
            connection = webRtcPeerManager.answer(offerSdp, turnServer, udpPorts, new WebRtcPeerManager.PeerEvents() {
                @Override
                public void onChannelOpen(int udpPort, PeerChannel channel) {
                    onHostChannel(session, peer, udpPort, channel);
                }

                @Override
                public void onFailed() {
                    dropPeer(session, peer, "the connection failed");
                }
            });
        } catch (RuntimeException e) {
            SculkLink.LOGGER.warn("Cannot accept a WebRTC offer: {}", e.getMessage());
            dropPeer(session, peer, "WebRTC unavailable");
            return;
        }
        synchronized (lock) {
            if (peer.phase == Phase.CLOSED) {
                runOnEventThread(connection::close);
                return;
            }
            peer.connection = connection;
        }
        connection.localDescription().whenComplete((sdp, err) -> {
            if (err != null) {
                dropPeer(session, peer, "no WebRTC answer");
                return;
            }
            synchronized (lock) {
                if (!isLive(session) || peer.sealed == null) {
                    return;
                }
                try {
                    sendIfActive(session, peer.key.profileId(), peer.sealed.seal(new SealedPayload.Answer(sdp)));
                } catch (IllegalArgumentException e) {
                    SculkLink.LOGGER.warn("The WebRTC answer does not fit in a signaling message");
                    dropPeer(session, peer, "answer too long");
                }
            }
        });
    }

    private void onHostChannel(ActiveSession session, HostPeer peer, int udpPort, PeerChannel channel) {
        UUID fromProfileId = peer.key.profileId();
        if (allowedName(session, fromProfileId) == null) {
            SculkLink.LOGGER.debug("Closing WebRTC channel from {}: access removed", fromProfileId);
            dropPeer(session, peer, "access removed");
            return;
        }
        synchronized (lock) {
            if (!isLive(session) || peer.phase == Phase.CLOSED) {
                return;
            }
        }
        boolean game = udpPort == WebRtcPeerManager.GAME_CHANNEL;
        try {
            // Forwarding starts only under the lock, which session end also takes.
            LocalUdpBridge udpBridge = game ? null : LocalUdpBridge.prepareForLocalServer(channel, udpPort);
            LocalTcpBridge tcpBridge = game ? LocalTcpBridge.prepareForLocalServer(channel, session.port) : null;
            AutoCloseable bridge = game ? tcpBridge : udpBridge;
            boolean registered;
            synchronized (lock) {
                registered = isLive(session) && peer.phase != Phase.CLOSED;
                if (registered) {
                    peer.bridges.add(bridge);
                    if (game) {
                        peer.phase = Phase.CONNECTED;
                        peer.deadline.cancel(false);
                        // Bind the profile before any data reaches the server.
                        int sourcePort = tcpBridge.sourcePort();
                        bridgeLogins.put(sourcePort, fromProfileId);
                        tcpBridge.setCloseListener(() -> {
                            bridgeLogins.remove(sourcePort, fromProfileId);
                            dropPeer(session, peer, GAME_CLOSED);
                        });
                        tcpBridge.startForwarding();
                    } else {
                        udpBridge.startForwarding();
                    }
                }
            }
            if (!registered) {
                SculkLink.LOGGER.debug("Closing bridge from {}: the session ended", fromProfileId);
                closeQuietly(bridge);
                return;
            }
            if (game) {
                SculkLink.LOGGER.info("Bridged WebRTC peer {} to integrated server port {}", fromProfileId, session.port);
            } else {
                SculkLink.LOGGER.info("Bridged WebRTC UDP port {} for peer {}", udpPort, fromProfileId);
            }
        } catch (Exception e) {
            SculkLink.LOGGER.warn("Failed to bridge WebRTC peer to local server", e);
            if (game) {
                dropPeer(session, peer, "no local connection");
            } else {
                channel.close();
            }
        }
    }

    /** Call while holding {@code lock}. */
    private void setDeadline(ActiveSession session, HostPeer peer, long seconds) {
        if (peer.deadline != null) {
            peer.deadline.cancel(false);
        }
        Phase phase = peer.phase;
        try {
            peer.deadline = deadlineTimer.schedule(() -> {
                synchronized (lock) {
                    // A challenge and its proof check share one deadline.
                    boolean unchanged = peer.phase == phase || (phase == Phase.CHALLENGED && peer.phase == Phase.VERIFYING);
                    if (unchanged) {
                        dropPeer(session, peer, "deadline passed");
                    }
                }
            }, seconds, TimeUnit.SECONDS);
        } catch (RejectedExecutionException e) {
            dropPeer(session, peer, "shutdown");
        }
    }

    /** The only way a guest session ends. Safe to call more than once. */
    private void dropPeer(ActiveSession session, HostPeer peer, String reason) {
        List<AutoCloseable> bridges;
        WebRtcPeerManager.Peer connection;
        synchronized (lock) {
            if (peer.phase == Phase.CLOSED) {
                return;
            }
            peer.phase = Phase.CLOSED;
            session.peers.remove(peer.key, peer);
            if (peer.deadline != null) {
                peer.deadline.cancel(false);
            }
            peer.sealed = null;
            peer.transcript = null;
            bridges = List.copyOf(peer.bridges);
            peer.bridges.clear();
            connection = peer.connection;
            peer.connection = null;
        }
        runOnEventThread(() -> {
            bridges.forEach(P2pHostSession::closeQuietly);
            if (connection != null) {
                closeConnection(connection, reason);
            }
            SculkLink.LOGGER.debug("Guest session of {} ended: {}", peer.accountName, reason);
        });
    }

    private void closeConnection(WebRtcPeerManager.Peer connection, String reason) {
        // Give queued data, such as a disconnect reason, time to reach the guest.
        if (GAME_CLOSED.equals(reason)) {
            try {
                deadlineTimer.schedule(connection::close, DRAIN_SECONDS, TimeUnit.SECONDS);
                return;
            } catch (RejectedExecutionException e) {
                SculkLink.LOGGER.debug("Closing a WebRTC peer without a delay during shutdown");
            }
        }
        connection.close();
    }

    private static void closeQuietly(AutoCloseable resource) {
        try {
            resource.close();
        } catch (Exception e) {
            SculkLink.LOGGER.debug("Error closing a bridge: {}", e.getMessage());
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

    // At most four ports, voice chat first.
    private static List<Integer> collectActiveUdpPorts(int serverPort) {
        if (!SculkLink.getConfig().enableUdpBridge) {
            return List.of();
        }
        Set<Integer> ports = new LinkedHashSet<>();
        ports.add(detectSimpleVoiceChatPort());
        ports.addAll(SculkLink.getConfig().udpBridgePorts);
        ports.add(serverPort);
        return ports.stream()
            .filter(port -> port != null && SealedPayload.isUdpPort(port))
            .limit(SealedPayload.MAX_UDP_PORTS)
            .toList();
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
        // Guarded by the host lock.
        ScheduledFuture<?> upnpRenewal;
        final Map<PeerKey, HostPeer> peers = new HashMap<>();
        final LinkedHashSet<String> usedSids = new LinkedHashSet<>();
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

        boolean sidInUse(String sid) {
            return peers.keySet().stream().anyMatch(key -> key.sid().equals(sid));
        }

        // Forgetting old IDs is safe because the relay time check rejects old messages.
        void rememberSid(String sid) {
            if (usedSids.size() >= MAX_REMEMBERED_SIDS) {
                usedSids.remove(usedSids.iterator().next());
            }
            usedSids.add(sid);
        }

        long count(UUID profileId, boolean pending) {
            return peers.values().stream()
                .filter(peer -> profileId == null || peer.key.profileId().equals(profileId))
                .filter(peer -> pending == (peer.phase == Phase.CHALLENGED || peer.phase == Phase.VERIFYING))
                .count();
        }
    }

    private record PeerKey(UUID profileId, String sid) {
    }

    private enum Phase {
        CHALLENGED,
        VERIFYING,
        ACCEPTED,
        NEGOTIATING,
        CONNECTED,
        CLOSED
    }

    private static final class HostPeer {
        final PeerKey key;
        final String accountName;
        final List<AutoCloseable> bridges = new ArrayList<>();
        Phase phase = Phase.CHALLENGED;
        byte[] transcript;
        SealedSession sealed;
        List<Integer> udpPorts = List.of();
        CompletableFuture<RTCIceServer> turn;
        ScheduledFuture<?> deadline;
        WebRtcPeerManager.Peer connection;

        HostPeer(PeerKey key, String accountName) {
            this.key = key;
            this.accountName = accountName;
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
}
