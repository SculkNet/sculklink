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
import dev.onvoid.webrtc.SetSessionDescriptionObserver;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.signaling.P2pSignalMessage;
import net.sculknet.sculklink.signaling.SignalingClient;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

public final class WebRtcPeerManager implements AutoCloseable {
    public static final String DATA_CHANNEL_LABEL = "sculklink-mc";
    public static final String UDP_CHANNEL_PREFIX = "sculklink-udp-";

    public static int parseUdpChannelPort(String label) {
        if (label == null || !label.startsWith(UDP_CHANNEL_PREFIX)) {
            return -1;
        }
        try {
            int port = Integer.parseInt(label.substring(UDP_CHANNEL_PREFIX.length()));
            return (port >= 1024 && port <= 65535) ? port : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private final HttpClient httpClient;
    private final Path configDir;
    private volatile PeerConnectionFactory factory;
    private volatile boolean unavailable;
    private final Map<String, PeerEntry> peers = new ConcurrentHashMap<>();

    public WebRtcPeerManager(HttpClient httpClient, Path configDir) {
        this.httpClient = httpClient;
        this.configDir = configDir;
    }

    public void preloadAsync() {
        CompletableFuture.runAsync(this::isAvailable);
    }

    public synchronized boolean isAvailable() {
        if (unavailable) {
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

    public CompletableFuture<RTCDataChannel> createClientOffer(
        UUID hostProfileId,
        String sessionId,
        RTCIceServer turnServer,
        SignalingClient signaling,
        List<Integer> udpPorts,
        BiConsumer<Integer, RTCDataChannel> onUdpChannelOpen
    ) {
        CompletableFuture<RTCDataChannel> future = new CompletableFuture<>();
        if (!isAvailable()) {
            future.completeExceptionally(new IllegalStateException("WebRTC native runtime unavailable"));
            return future;
        }
        CompletableFuture<Void> gatheringDone = new CompletableFuture<>();
        RTCPeerConnection pc = createPeerConnection(hostProfileId, sessionId, turnServer, null, gatheringDone);
        RTCDataChannelInit init = new RTCDataChannelInit();
        init.ordered = true;
        RTCDataChannel channel = pc.createDataChannel(DATA_CHANNEL_LABEL, init);
        channel.registerObserver(new RTCDataChannelObserver() {
            @Override
            public void onBufferedAmountChange(long previousAmount) {
            }

            @Override
            public void onStateChange() {
                if (channel.getState() == RTCDataChannelState.OPEN) {
                    future.complete(channel);
                }
            }

            @Override
            public void onMessage(RTCDataChannelBuffer buffer) {
            }
        });

        List<RTCDataChannel> extraChannels = new ArrayList<>();
        if (udpPorts != null && onUdpChannelOpen != null) {
            for (Integer portObj : udpPorts) {
                if (portObj == null || portObj < 1024 || portObj > 65535) {
                    continue;
                }
                int port = portObj;
                RTCDataChannelInit udpInit = new RTCDataChannelInit();
                udpInit.ordered = false;
                udpInit.maxRetransmits = 0;
                RTCDataChannel udpChannel = pc.createDataChannel(UDP_CHANNEL_PREFIX + port, udpInit);
                extraChannels.add(udpChannel);
                udpChannel.registerObserver(new RTCDataChannelObserver() {
                    @Override
                    public void onBufferedAmountChange(long previousAmount) {
                    }

                    @Override
                    public void onStateChange() {
                        if (udpChannel.getState() == RTCDataChannelState.OPEN) {
                            onUdpChannelOpen.accept(port, udpChannel);
                        }
                    }

                    @Override
                    public void onMessage(RTCDataChannelBuffer buffer) {
                    }
                });
            }
        }

        peers.put(sessionId, new PeerEntry(pc, channel, extraChannels));
        AtomicBoolean offerSent = new AtomicBoolean(false);
        pc.createOffer(new RTCOfferOptions(), new CreateSessionDescriptionObserver() {
            @Override
            public void onSuccess(RTCSessionDescription description) {
                pc.setLocalDescription(description, noopSetObserver("client local offer"));
                gatheringDone.completeOnTimeout(null, 1500, TimeUnit.MILLISECONDS)
                    .thenRun(() -> {
                        if (!offerSent.compareAndSet(false, true)) {
                            return;
                        }
                        RTCSessionDescription localDesc = pc.getLocalDescription();
                        String sdp = localDesc != null ? localDesc.sdp : description.sdp;
                        signaling.sendClientMessage(hostProfileId, P2pSignalMessage.offer(sessionId, sdp))
                            .whenComplete((ignored, err) -> {
                                if (err != null) {
                                    future.completeExceptionally(err);
                                    closePeer(sessionId);
                                }
                            });
                    });
            }

            @Override
            public void onFailure(String error) {
                future.completeExceptionally(new IllegalStateException("Failed to create WebRTC offer: " + error));
                closePeer(sessionId);
            }
        });
        return future;
    }

    public void acceptClientOfferAsHost(
        UUID guestPmid,
        String sessionId,
        String remoteSdp,
        RTCIceServer turnServer,
        SignalingClient signaling,
        Consumer<RTCDataChannel> onChannelOpen
    ) {
        if (!isAvailable()) {
            SculkLink.LOGGER.warn("Cannot accept WebRTC offer: native runtime unavailable");
            return;
        }
        CompletableFuture<Void> gatheringDone = new CompletableFuture<>();
        RTCPeerConnection pc = createPeerConnection(guestPmid, sessionId, turnServer, channel -> {
            if (channel.getState() == RTCDataChannelState.OPEN) {
                onChannelOpen.accept(channel);
                return;
            }
            channel.registerObserver(new RTCDataChannelObserver() {
                @Override
                public void onBufferedAmountChange(long previousAmount) {
                }

                @Override
                public void onStateChange() {
                    if (channel.getState() == RTCDataChannelState.OPEN) {
                        onChannelOpen.accept(channel);
                    }
                }

                @Override
                public void onMessage(RTCDataChannelBuffer buffer) {
                }
            });
        }, gatheringDone);

        peers.put(sessionId, new PeerEntry(pc, null, List.of()));
        AtomicBoolean answerSent = new AtomicBoolean(false);
        RTCSessionDescription offer = new RTCSessionDescription(RTCSdpType.OFFER, remoteSdp);
        pc.setRemoteDescription(offer, new SetSessionDescriptionObserver() {
            @Override
            public void onSuccess() {
                pc.createAnswer(new RTCAnswerOptions(), new CreateSessionDescriptionObserver() {
                    @Override
                    public void onSuccess(RTCSessionDescription answer) {
                        pc.setLocalDescription(answer, noopSetObserver("host local answer"));
                        gatheringDone.completeOnTimeout(null, 1500, TimeUnit.MILLISECONDS)
                            .thenRun(() -> {
                                if (!answerSent.compareAndSet(false, true)) {
                                    return;
                                }
                                RTCSessionDescription localDesc = pc.getLocalDescription();
                                String sdp = localDesc != null ? localDesc.sdp : answer.sdp;
                                signaling.sendClientMessage(guestPmid, P2pSignalMessage.answer(sessionId, sdp))
                                    .whenComplete((ignored, err) -> {
                                        if (err != null) {
                                            SculkLink.LOGGER.warn("Failed to send WebRTC answer: {}", err.getMessage());
                                            closePeer(sessionId);
                                        }
                                    });
                            });
                    }

                    @Override
                    public void onFailure(String error) {
                        SculkLink.LOGGER.warn("Failed to create WebRTC answer: {}", error);
                        closePeer(sessionId);
                    }
                });
            }

            @Override
            public void onFailure(String error) {
                SculkLink.LOGGER.warn("Failed to set remote WebRTC offer: {}", error);
                closePeer(sessionId);
            }
        });
    }

    public void handleRemoteAnswer(String sessionId, String answerSdp) {
        PeerEntry entry = peers.get(sessionId);
        if (entry == null) {
            return;
        }
        RTCSessionDescription answer = new RTCSessionDescription(RTCSdpType.ANSWER, answerSdp);
        entry.connection().setRemoteDescription(answer, noopSetObserver("client remote answer"));
    }

    public void handleRemoteIceCandidate(String sessionId, String candidate, String sdpMid, int sdpMLineIndex) {
        PeerEntry entry = peers.get(sessionId);
        if (entry == null || candidate == null) {
            return;
        }
        entry.connection().addIceCandidate(new RTCIceCandidate(sdpMid != null ? sdpMid : "0", sdpMLineIndex, candidate));
    }

    public void closePeer(String sessionId) {
        PeerEntry entry = peers.remove(sessionId);
        if (entry != null) {
            for (RTCDataChannel extra : entry.extraChannels()) {
                try {
                    extra.close();
                } catch (RuntimeException e) {
                    SculkLink.LOGGER.debug("Error closing extra WebRTC channel for {}: {}", sessionId, e.getMessage());
                }
            }
            try {
                if (entry.channel() != null) {
                    entry.channel().close();
                }
            } catch (RuntimeException e) {
                SculkLink.LOGGER.debug("Error closing WebRTC data channel for {}: {}", sessionId, e.getMessage());
            }
            try {
                entry.connection().close();
            } catch (RuntimeException e) {
                SculkLink.LOGGER.debug("Error closing WebRTC peer connection for {}: {}", sessionId, e.getMessage());
            }
        }
    }

    public void closeAllPeers() {
        for (String id : List.copyOf(peers.keySet())) {
            closePeer(id);
        }
    }

    private RTCPeerConnection createPeerConnection(
        UUID remoteProfileId,
        String sessionId,
        RTCIceServer turnServer,
        Consumer<RTCDataChannel> onIncomingChannel,
        CompletableFuture<Void> gatheringDone
    ) {
        RTCConfiguration config = new RTCConfiguration();
        config.iceTransportPolicy = RTCIceTransportPolicy.ALL;
        if (turnServer != null) {
            config.iceServers.add(turnServer);
        }
        for (String stun : SculkLink.getConfig().stunServers) {
            RTCIceServer server = new RTCIceServer();
            server.urls.add(stun);
            config.iceServers.add(server);
        }
        return factory.createPeerConnection(config, new PeerConnectionObserver() {
            @Override
            public void onIceCandidate(RTCIceCandidate candidate) {
                // Candidates are bundled into the local SDP and sent once gathering completes.
            }

            @Override
            public void onIceGatheringChange(RTCIceGatheringState state) {
                if (state == RTCIceGatheringState.COMPLETE) {
                    gatheringDone.complete(null);
                }
            }

            @Override
            public void onDataChannel(RTCDataChannel dataChannel) {
                if (onIncomingChannel != null) {
                    onIncomingChannel.accept(dataChannel);
                }
            }

            @Override
            public void onConnectionChange(RTCPeerConnectionState state) {
                if (state == RTCPeerConnectionState.FAILED || state == RTCPeerConnectionState.CLOSED) {
                    closePeer(sessionId);
                }
            }
        });
    }

    private static SetSessionDescriptionObserver noopSetObserver(String label) {
        return new SetSessionDescriptionObserver() {
            @Override
            public void onSuccess() {
            }

            @Override
            public void onFailure(String error) {
                SculkLink.LOGGER.warn("WebRTC setDescription failed ({}): {}", label, error);
            }
        };
    }

    @Override
    public void close() {
        closeAllPeers();
        PeerConnectionFactory f = factory;
        factory = null;
        if (f != null) {
            try {
                f.dispose();
            } catch (RuntimeException e) {
                SculkLink.LOGGER.debug("Error disposing WebRTC PeerConnectionFactory: {}", e.getMessage());
            }
        }
    }

    private record PeerEntry(RTCPeerConnection connection, RTCDataChannel channel, List<RTCDataChannel> extraChannels) {
    }
}
