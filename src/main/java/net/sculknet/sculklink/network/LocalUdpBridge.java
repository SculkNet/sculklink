package net.sculknet.sculklink.network;

import dev.onvoid.webrtc.RTCDataChannel;
import dev.onvoid.webrtc.RTCDataChannelBuffer;
import dev.onvoid.webrtc.RTCDataChannelObserver;
import dev.onvoid.webrtc.RTCDataChannelState;
import net.sculknet.sculklink.SculkLink;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

public final class LocalUdpBridge implements AutoCloseable {
    private static final int MAX_DATAGRAM_BYTES = 4096;

    private final RTCDataChannel channel;
    private final DatagramSocket socket;
    private final InetAddress loopback;
    private final int fixedTargetPort;
    private volatile int dynamicTargetPort = -1;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private LocalUdpBridge(RTCDataChannel channel, DatagramSocket socket, InetAddress loopback, int fixedTargetPort) {
        this.channel = channel;
        this.socket = socket;
        this.loopback = loopback;
        this.fixedTargetPort = fixedTargetPort;
    }

    private static InetAddress ipv4Loopback() throws IOException {
        return InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
    }

    /**
     * Host side: forwards datagrams between the WebRTC channel and 127.0.0.1:localServerPort.
     */
    public static LocalUdpBridge attachToLocalServer(RTCDataChannel channel, int localServerPort) throws IOException {
        InetAddress loopback = ipv4Loopback();
        DatagramSocket sock = new DatagramSocket(0, loopback);
        LocalUdpBridge bridge = new LocalUdpBridge(channel, sock, loopback, localServerPort);
        bridge.start();
        return bridge;
    }

    /** Does not forward until {@link #startForwarding()} is called. */
    public static LocalUdpBridge prepareForLocalServer(RTCDataChannel channel, int localServerPort) throws IOException {
        InetAddress loopback = ipv4Loopback();
        DatagramSocket sock = new DatagramSocket(0, loopback);
        return new LocalUdpBridge(channel, sock, loopback, localServerPort);
    }

    public void startForwarding() {
        if (!closed.get()) {
            start();
        }
    }

    /**
     * Client side: binds 127.0.0.1:localListenPort so local mods (e.g. Simple Voice Chat)
     * can send UDP datagrams to 127.0.0.1:localListenPort and receive replies over WebRTC.
     */
    public static LocalUdpBridge listenForLocalClient(RTCDataChannel channel, int localListenPort) throws IOException {
        InetAddress loopback = ipv4Loopback();
        DatagramSocket sock = new DatagramSocket(localListenPort, loopback);
        LocalUdpBridge bridge = new LocalUdpBridge(channel, sock, loopback, -1);
        bridge.start();
        return bridge;
    }

    private void start() {
        channel.registerObserver(new RTCDataChannelObserver() {
            @Override
            public void onBufferedAmountChange(long previousAmount) {
            }

            @Override
            public void onStateChange() {
                RTCDataChannelState state = channel.getState();
                if (state == RTCDataChannelState.CLOSING || state == RTCDataChannelState.CLOSED) {
                    close();
                }
            }

            @Override
            public void onMessage(RTCDataChannelBuffer buffer) {
                if (closed.get()) {
                    return;
                }
                int targetPort = fixedTargetPort > 0 ? fixedTargetPort : dynamicTargetPort;
                if (targetPort <= 0) {
                    return;
                }
                try {
                    ByteBuffer data = buffer.data;
                    int len = data.remaining();
                    if (len <= 0 || len > MAX_DATAGRAM_BYTES) {
                        return;
                    }
                    byte[] bytes = new byte[len];
                    data.get(bytes);
                    DatagramPacket packet = new DatagramPacket(bytes, len, loopback, targetPort);
                    socket.send(packet);
                } catch (IOException e) {
                    if (!closed.get()) {
                        SculkLink.LOGGER.debug("UDP bridge send failed: {}", e.getMessage());
                    }
                }
            }
        });

        Thread pumpThread = new Thread(this::pumpUdpToWebRtc, "SculkLink-UdpPump");
        pumpThread.setDaemon(true);
        pumpThread.start();
    }

    private void pumpUdpToWebRtc() {
        byte[] buf = new byte[MAX_DATAGRAM_BYTES];
        DatagramPacket packet = new DatagramPacket(buf, buf.length);
        try {
            while (!closed.get()) {
                socket.receive(packet);
                if (closed.get()) {
                    break;
                }
                if (fixedTargetPort < 0) {
                    dynamicTargetPort = packet.getPort();
                }
                if (channel.getState() != RTCDataChannelState.OPEN) {
                    continue;
                }
                int len = packet.getLength();
                if (len <= 0) {
                    continue;
                }
                ByteBuffer slice = ByteBuffer.allocateDirect(len);
                slice.put(packet.getData(), packet.getOffset(), len);
                slice.flip();
                channel.send(new RTCDataChannelBuffer(slice, true));
            }
        } catch (Exception e) {
            if (!closed.get()) {
                SculkLink.LOGGER.debug("UDP-to-WebRTC pump stopped: {}", e.getMessage());
            }
        } finally {
            close();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            socket.close();
        } catch (RuntimeException e) {
            SculkLink.LOGGER.debug("Error closing UDP bridge socket: {}", e.getMessage());
        }
        try {
            if (channel.getState() != RTCDataChannelState.CLOSED) {
                channel.close();
            }
        } catch (RuntimeException e) {
            SculkLink.LOGGER.debug("Error closing UDP bridge WebRTC channel: {}", e.getMessage());
        }
    }
}
