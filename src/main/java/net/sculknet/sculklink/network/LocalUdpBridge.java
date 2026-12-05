package net.sculknet.sculklink.network;

import dev.onvoid.webrtc.RTCDataChannelBuffer;
import dev.onvoid.webrtc.RTCDataChannelObserver;
import dev.onvoid.webrtc.RTCDataChannelState;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.transport.PeerChannel;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.PortUnreachableException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/** The host socket is connected to the server. The guest side serves only the first local source. */
public final class LocalUdpBridge implements AutoCloseable {
    private static final int MAX_DATAGRAM_BYTES = 4096;

    private final PeerChannel channel;
    private final DatagramSocket socket;
    private final InetAddress loopback;
    private final int fixedTargetPort;
    private volatile SocketAddress pinnedSource;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private LocalUdpBridge(PeerChannel channel, DatagramSocket socket, InetAddress loopback, int fixedTargetPort) {
        this.channel = channel;
        this.socket = socket;
        this.loopback = loopback;
        this.fixedTargetPort = fixedTargetPort;
    }

    private static InetAddress ipv4Loopback() throws IOException {
        return InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
    }

    public static LocalUdpBridge prepareForLocalServer(PeerChannel channel, int localServerPort) throws IOException {
        InetAddress loopback = ipv4Loopback();
        DatagramSocket sock = new DatagramSocket(0, loopback);
        try {
            sock.connect(loopback, localServerPort);
        } catch (RuntimeException e) {
            sock.close();
            throw new IOException("Could not connect the local UDP socket", e);
        }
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
    public static LocalUdpBridge listenForLocalClient(PeerChannel channel, int localListenPort) throws IOException {
        InetAddress loopback = ipv4Loopback();
        DatagramSocket sock = new DatagramSocket(localListenPort, loopback);
        LocalUdpBridge bridge = new LocalUdpBridge(channel, sock, loopback, -1);
        bridge.start();
        return bridge;
    }

    private void start() {
        channel.register(new RTCDataChannelObserver() {
            @Override
            public void onBufferedAmountChange(long previousAmount) {
            }

            @Override
            public void onStateChange() {
                RTCDataChannelState state = channel.state();
                if (state == RTCDataChannelState.CLOSING || state == RTCDataChannelState.CLOSED) {
                    close();
                }
            }

            @Override
            public void onMessage(RTCDataChannelBuffer buffer) {
                if (closed.get()) {
                    return;
                }
                SocketAddress target = fixedTargetPort > 0 ? new InetSocketAddress(loopback, fixedTargetPort) : pinnedSource;
                if (target == null) {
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
                    DatagramPacket packet = new DatagramPacket(bytes, len, target);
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
                packet.setLength(buf.length);
                try {
                    socket.receive(packet);
                } catch (PortUnreachableException e) {
                    // Nothing listens on the server port yet. A later datagram can still work.
                    continue;
                }
                if (closed.get()) {
                    break;
                }
                if (fixedTargetPort < 0) {
                    if (pinnedSource == null) {
                        pinnedSource = packet.getSocketAddress();
                    } else if (!pinnedSource.equals(packet.getSocketAddress())) {
                        continue;
                    }
                }
                if (channel.state() != RTCDataChannelState.OPEN) {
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
            if (channel.state() != RTCDataChannelState.CLOSED) {
                channel.close();
            }
        } catch (RuntimeException e) {
            SculkLink.LOGGER.debug("Error closing UDP bridge WebRTC channel: {}", e.getMessage());
        }
    }
}
