package net.sculknet.sculklink.transport;

import dev.onvoid.webrtc.CreateSessionDescriptionObserver;
import dev.onvoid.webrtc.PeerConnectionFactory;
import dev.onvoid.webrtc.PeerConnectionObserver;
import dev.onvoid.webrtc.RTCAnswerOptions;
import dev.onvoid.webrtc.RTCConfiguration;
import dev.onvoid.webrtc.RTCDataChannel;
import dev.onvoid.webrtc.RTCDataChannelBuffer;
import dev.onvoid.webrtc.RTCDataChannelInit;
import dev.onvoid.webrtc.RTCDataChannelObserver;
import dev.onvoid.webrtc.RTCDataChannelState;
import dev.onvoid.webrtc.RTCIceCandidate;
import dev.onvoid.webrtc.RTCIceGatheringState;
import dev.onvoid.webrtc.RTCIceServer;
import dev.onvoid.webrtc.RTCIceTransportPolicy;
import dev.onvoid.webrtc.RTCOfferOptions;
import dev.onvoid.webrtc.RTCPeerConnection;
import dev.onvoid.webrtc.RTCPeerConnectionState;
import dev.onvoid.webrtc.RTCSdpType;
import dev.onvoid.webrtc.RTCSessionDescription;
import dev.onvoid.webrtc.RTCStats;
import dev.onvoid.webrtc.RTCStatsReport;
import dev.onvoid.webrtc.RTCStatsType;
import dev.onvoid.webrtc.SetSessionDescriptionObserver;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.signaling.SealedPayload;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** No trickle ICE. {@link Peer#close()} is the one place that disposes native objects. */
public final class WebRtcPeerManager implements AutoCloseable {
    public static final String DATA_CHANNEL_LABEL = "sculklink-mc";
    public static final String UDP_CHANNEL_PREFIX = "sculklink-udp-";
    public static final int GAME_CHANNEL = -1;
    private static final long GATHERING_TIMEOUT_MS = 1500;

    /** Called on WebRTC threads, so implementations must not block. */
    public interface PeerEvents {
        void onChannelOpen(int udpPort, PeerChannel channel);

        void onFailed();
    }

    private final HttpClient httpClient;
    private final Path configDir;
    private final Set<Peer> peers = ConcurrentHashMap.newKeySet();
    // Native close and dispose never run inside a WebRTC callback.
    private final ExecutorService releaseExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SculkLink-WebRtc-Release");
        t.setDaemon(true);
        return t;
    });
    private volatile PeerConnectionFactory factory;
    private volatile boolean unavailable;
    private volatile boolean closed;

    public WebRtcPeerManager(HttpClient httpClient, Path configDir) {
        this.httpClient = httpClient;
        this.configDir = configDir;
    }

    public void preloadAsync() {
        CompletableFuture.runAsync(this::isAvailable);
    }

    public synchronized boolean isAvailable() {
        if (unavailable || closed) {
            return false;
        }
        if (factory != null) {
            return true;
        }
        try {
            if (!WebRtcNativeLoader.ensureLoaded(httpClient, configDir)) {
                return false;
            }
            factory = new PeerConnectionFactory();
            SculkLink.LOGGER.info("WebRTC PeerConnectionFactory initialized");
            return true;
        } catch (Throwable t) {
            unavailable = true;
            SculkLink.LOGGER.warn("WebRTC native runtime unavailable on this platform: {}", t.getMessage());
            return false;
        }
    }

    public Peer offer(List<RTCIceServer> turnServers, List<Integer> udpPorts, PeerEvents events) {
        Peer peer = createPeer(turnServers, Map.of(), events);
        try {
            peer.call(pc -> {
                peer.createChannel(pc, DATA_CHANNEL_LABEL, GAME_CHANNEL);
                for (int port : udpPorts) {
                    peer.createChannel(pc, UDP_CHANNEL_PREFIX + port, port);
                }
                pc.createOffer(new RTCOfferOptions(), peer.localDescriptionObserver());
            });
        } catch (RuntimeException e) {
            peer.close();
            throw e;
        }
        return peer;
    }

    public Peer answer(String offerSdp, List<RTCIceServer> turnServers, List<Integer> udpPorts, PeerEvents events) {
        Map<String, Integer> expected = new HashMap<>();
        expected.put(DATA_CHANNEL_LABEL, GAME_CHANNEL);
        for (int port : udpPorts) {
            expected.put(UDP_CHANNEL_PREFIX + port, port);
        }
        Peer peer = createPeer(turnServers, expected, events);
        try {
            peer.call(pc -> pc.setRemoteDescription(
                new RTCSessionDescription(RTCSdpType.OFFER, offerSdp),
                new SetSessionDescriptionObserver() {
                    @Override
                    public void onSuccess() {
                        peer.call(connection -> connection.createAnswer(new RTCAnswerOptions(), peer.localDescriptionObserver()));
                    }

                    @Override
                    public void onFailure(String error) {
                        peer.localSdp.completeExceptionally(new IllegalStateException("Could not apply the WebRTC offer"));
                    }
                }));
        } catch (RuntimeException e) {
            peer.close();
            throw e;
        }
        return peer;
    }

    private Peer createPeer(List<RTCIceServer> turnServers, Map<String, Integer> expectedChannels, PeerEvents events) {
        if (!isAvailable()) {
            throw new IllegalStateException("WebRTC native runtime unavailable");
        }
        RTCConfiguration config = new RTCConfiguration();
        config.iceTransportPolicy = RTCIceTransportPolicy.ALL;
        config.iceServers.addAll(turnServers);
        for (String stun : SculkLink.getConfig().stunServers) {
            RTCIceServer server = new RTCIceServer();
            server.urls.add(stun);
            config.iceServers.add(server);
        }
        Peer peer = new Peer(expectedChannels, events,
            new GatheringTarget(SculkLink.getConfig().stunServers, turnServers));
        synchronized (this) {
            if (closed || factory == null) {
                throw new IllegalStateException("WebRTC is shut down");
            }
            peer.attach(factory.createPeerConnection(config, peer.observer()));
            peers.add(peer);
        }
        return peer;
    }

    @Override
    public void close() {
        PeerConnectionFactory f;
        synchronized (this) {
            closed = true;
            f = factory;
            factory = null;
        }
        for (Peer peer : List.copyOf(peers)) {
            peer.close();
        }
        releaseExecutor.shutdown();
        try {
            if (!releaseExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (f != null) {
            try {
                f.dispose();
            } catch (RuntimeException e) {
                SculkLink.LOGGER.debug("Error disposing WebRTC PeerConnectionFactory: {}", e.getMessage());
            }
        }
    }

    /** WebRTC drops repeated addresses, so with several STUN servers the time limit can apply. */
    private static final class GatheringTarget {
        private final int stunServers;
        private final int turnServers;
        private final Map<String, Integer> turnServerByUrl = new HashMap<>();
        private final Set<String> answered = new HashSet<>();
        private final Set<Integer> relayServers = new HashSet<>();
        private boolean reflexiveSeen;
        private boolean relaySeen;

        GatheringTarget(List<String> configured, List<RTCIceServer> turn) {
            this.stunServers = (int) configured.stream().distinct().count();
            this.turnServers = turn.size();
            for (int i = 0; i < turn.size(); i++) {
                for (String url : turn.get(i).urls) {
                    turnServerByUrl.put(url, i);
                }
            }
        }

        synchronized boolean add(RTCIceCandidate candidate) {
            if (candidate.sdp.contains(" typ srflx")) {
                reflexiveSeen = true;
                if (candidate.serverUrl != null && candidate.serverUrl.startsWith("stun:")) {
                    answered.add(candidate.serverUrl);
                }
            } else if (candidate.sdp.contains(" typ relay")) {
                relaySeen = true;
                Integer server = candidate.serverUrl == null ? null : turnServerByUrl.get(candidate.serverUrl);
                if (server != null) {
                    relayServers.add(server);
                }
            }
            boolean stunDone = stunServers == 1 ? reflexiveSeen : answered.size() >= stunServers;
            // Without a server URL on the candidate, one relay candidate has to do.
            boolean relayDone = turnServers == 0
                || relayServers.size() >= turnServers
                || (relaySeen && relayServers.isEmpty() && turnServers == 1);
            return stunDone && relayDone;
        }
    }

    public final class Peer implements AutoCloseable {
        private final PeerEvents events;
        private final GatheringTarget gatheringTarget;
        private final CompletableFuture<String> localSdp = new CompletableFuture<>();
        private final CompletableFuture<Void> gatheringDone = new CompletableFuture<>();
        private final AtomicBoolean answerApplied = new AtomicBoolean();

        // Guarded by this peer's monitor.
        private final Map<String, Integer> expectedChannels;
        private final List<PeerChannel> channels = new ArrayList<>();
        private boolean closed;

        private volatile RTCPeerConnection connection;
        private NativeGuard guard;

        private Peer(Map<String, Integer> expectedChannels, PeerEvents events, GatheringTarget gatheringTarget) {
            this.gatheringTarget = gatheringTarget;
            this.expectedChannels = new HashMap<>(expectedChannels);
            this.events = events;
        }

        private void attach(RTCPeerConnection pc) {
            connection = pc;
            guard = new NativeGuard(releaseExecutor, () -> {
                try {
                    pc.close();
                } catch (RuntimeException e) {
                    SculkLink.LOGGER.debug("Error closing a WebRTC peer connection: {}", e.getMessage());
                }
            });
        }

        private void call(Consumer<RTCPeerConnection> action) {
            if (guard.enter()) {
                try {
                    action.accept(connection);
                } finally {
                    guard.exit();
                }
            }
        }

        public CompletableFuture<String> localDescription() {
            return localSdp;
        }

        public void applyAnswer(String sdp) {
            if (!answerApplied.compareAndSet(false, true)) {
                return;
            }
            call(pc -> pc.setRemoteDescription(new RTCSessionDescription(RTCSdpType.ANSWER, sdp), new SetSessionDescriptionObserver() {
                @Override
                public void onSuccess() {
                }

                @Override
                public void onFailure(String error) {
                    SculkLink.LOGGER.warn("Could not apply the WebRTC answer");
                    notifyFailed();
                }
            }));
        }

        @Override
        public void close() {
            List<PeerChannel> owned;
            synchronized (this) {
                if (closed) {
                    return;
                }
                closed = true;
                owned = List.copyOf(channels);
                channels.clear();
            }
            peers.remove(this);
            localSdp.completeExceptionally(new IllegalStateException("The peer closed"));
            // The release executor runs in order: channels first, then the connection.
            owned.forEach(PeerChannel::dispose);
            guard.release();
        }

        private synchronized boolean isClosed() {
            return closed;
        }

        private void notifyFailed() {
            if (!isClosed()) {
                events.onFailed();
            }
        }

        private PeerChannel own(RTCDataChannel dataChannel) {
            PeerChannel channel = new PeerChannel(dataChannel, releaseExecutor);
            synchronized (this) {
                if (!closed) {
                    channels.add(channel);
                    return channel;
                }
            }
            channel.dispose();
            return null;
        }

        private void createChannel(RTCPeerConnection pc, String label, int udpPort) {
            RTCDataChannelInit init = new RTCDataChannelInit();
            if (udpPort == GAME_CHANNEL) {
                init.ordered = true;
            } else {
                init.ordered = false;
                init.maxRetransmits = 0;
            }
            PeerChannel channel = own(pc.createDataChannel(label, init));
            if (channel != null) {
                awaitOpen(channel, udpPort);
            }
        }

        private void awaitOpen(PeerChannel channel, int udpPort) {
            AtomicBoolean opened = new AtomicBoolean();
            Runnable check = () -> {
                if (!isClosed() && channel.state() == RTCDataChannelState.OPEN && opened.compareAndSet(false, true)) {
                    events.onChannelOpen(udpPort, channel);
                }
            };
            channel.register(new RTCDataChannelObserver() {
                @Override
                public void onBufferedAmountChange(long previousAmount) {
                }

                @Override
                public void onStateChange() {
                    check.run();
                }

                @Override
                public void onMessage(RTCDataChannelBuffer buffer) {
                }
            });
            check.run();
        }

        // Check an incoming channel before any socket opens for it.
        private void onRemoteChannel(RTCDataChannel dataChannel) {
            String label = dataChannel.getLabel();
            Integer udpPort;
            synchronized (this) {
                udpPort = expectedChannels.remove(label);
            }
            if (udpPort == null) {
                SculkLink.LOGGER.debug("Rejecting an unexpected or repeated WebRTC data channel");
                new PeerChannel(dataChannel, releaseExecutor).dispose();
                return;
            }
            PeerChannel channel = own(dataChannel);
            if (channel != null) {
                awaitOpen(channel, udpPort);
            }
        }

        private CreateSessionDescriptionObserver localDescriptionObserver() {
            return new CreateSessionDescriptionObserver() {
                @Override
                public void onSuccess(RTCSessionDescription description) {
                    call(pc -> pc.setLocalDescription(description, new SetSessionDescriptionObserver() {
                        @Override
                        public void onSuccess() {
                        }

                        @Override
                        public void onFailure(String error) {
                            localSdp.completeExceptionally(new IllegalStateException("Could not apply the local description"));
                        }
                    }));
                    gatheringDone.completeOnTimeout(null, GATHERING_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        .thenRun(() -> call(pc -> {
                            RTCSessionDescription local = pc.getLocalDescription();
                            String sdp = local != null ? local.sdp : description.sdp;
                            localSdp.complete(SdpLimiter.limit(sdp, SealedPayload.MAX_SDP_CHARS));
                        }));
                }

                @Override
                public void onFailure(String error) {
                    localSdp.completeExceptionally(new IllegalStateException("Could not create a WebRTC description"));
                }
            };
        }

        private PeerConnectionObserver observer() {
            return new PeerConnectionObserver() {
                @Override
                public void onIceCandidate(RTCIceCandidate candidate) {
                    // Candidates are bundled into the local SDP, which already has this one.
                    if (gatheringTarget.add(candidate)) {
                        gatheringDone.complete(null);
                    }
                }

                @Override
                public void onIceGatheringChange(RTCIceGatheringState state) {
                    if (state == RTCIceGatheringState.COMPLETE) {
                        gatheringDone.complete(null);
                    }
                }

                @Override
                public void onDataChannel(RTCDataChannel dataChannel) {
                    onRemoteChannel(dataChannel);
                }

                @Override
                public void onConnectionChange(RTCPeerConnectionState state) {
                    if (state == RTCPeerConnectionState.CONNECTED) {
                        // Not from inside the observer callback.
                        CompletableFuture.runAsync(() -> call(pc -> pc.getStats(Peer::logConnectionPath)));
                    } else if (state == RTCPeerConnectionState.FAILED || state == RTCPeerConnectionState.CLOSED) {
                        notifyFailed();
                    }
                }
            };
        }

        private static void logConnectionPath(RTCStatsReport report) {
            Map<String, RTCStats> stats = report.getStats();
            RTCStats pair = null;
            for (RTCStats entry : stats.values()) {
                if (entry.getType() == RTCStatsType.TRANSPORT) {
                    pair = stats.get(String.valueOf(entry.getAttributes().get("selectedCandidatePairId")));
                }
            }
            if (pair == null) {
                for (RTCStats entry : stats.values()) {
                    Map<String, Object> attributes = entry.getAttributes();
                    if (entry.getType() == RTCStatsType.CANDIDATE_PAIR
                        && Boolean.TRUE.equals(attributes.get("nominated"))
                        && "succeeded".equals(String.valueOf(attributes.get("state")))) {
                        pair = entry;
                    }
                }
            }
            if (pair == null) {
                SculkLink.LOGGER.info("WebRTC connected, path unknown");
                return;
            }
            String local = candidateType(stats, pair.getAttributes().get("localCandidateId"));
            String remote = candidateType(stats, pair.getAttributes().get("remoteCandidateId"));
            String path;
            if ("relay".equals(local) || "relay".equals(remote)) {
                path = "through TURN";
            } else if ("host".equals(local) && "host".equals(remote)) {
                path = "directly on the local network";
            } else {
                path = "directly through NAT";
            }
            SculkLink.LOGGER.info("WebRTC connected {} (local {}, remote {})", path, local, remote);
        }

        private static String candidateType(Map<String, RTCStats> stats, Object id) {
            RTCStats candidate = id == null ? null : stats.get(String.valueOf(id));
            Object type = candidate == null ? null : candidate.getAttributes().get("candidateType");
            return type == null ? "unknown" : String.valueOf(type);
        }
    }
}
