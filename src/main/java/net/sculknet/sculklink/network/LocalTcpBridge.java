package net.sculknet.sculklink.network;

import dev.onvoid.webrtc.RTCDataChannel;
import dev.onvoid.webrtc.RTCDataChannelBuffer;
import dev.onvoid.webrtc.RTCDataChannelObserver;
import dev.onvoid.webrtc.RTCDataChannelState;
import net.sculknet.sculklink.SculkLink;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class LocalTcpBridge implements AutoCloseable {
    private static final int CHUNK_SIZE = 16 * 1024;
    private static final long MAX_BUFFERED_BYTES = 2 * 1024 * 1024;

    private final RTCDataChannel channel;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicReference<Runnable> closeListener = new AtomicReference<>();
    private volatile ServerSocket serverSocket;
    private volatile Socket tcpSocket;
    private volatile OutputStream tcpOut;
    private Thread pumpThread;

    private LocalTcpBridge(RTCDataChannel channel) {
        this.channel = channel;
    }

    private static InetAddress ipv4Loopback() throws IOException {
        return InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
    }

    public static LocalTcpBridge attachToLocalServer(RTCDataChannel channel, int lanPort) throws IOException {
        LocalTcpBridge bridge = new LocalTcpBridge(channel);
        Socket socket = new Socket(ipv4Loopback(), lanPort);
        socket.setTcpNoDelay(true);
        bridge.startSocket(socket);
        return bridge;
    }

    public static LocalTcpBridge prepareForLocalServer(RTCDataChannel channel, int lanPort) throws IOException {
        LocalTcpBridge bridge = new LocalTcpBridge(channel);
        Socket socket = new Socket(ipv4Loopback(), lanPort);
        socket.setTcpNoDelay(true);
        bridge.tcpSocket = socket;
        return bridge;
    }

    public void startForwarding() throws IOException {
        Socket socket = tcpSocket;
        if (closed.get() || socket == null) {
            return;
        }
        startSocket(socket);
    }

    public static LocalTcpBridge listenForLocalClient(RTCDataChannel channel) throws IOException {
        LocalTcpBridge bridge = new LocalTcpBridge(channel);
        ServerSocket listener = new ServerSocket(0, 4, ipv4Loopback());
        bridge.serverSocket = listener;
        bridge.registerChannelObserver();
        Thread acceptThread = new Thread(() -> {
            Socket accepted = null;
            try {
                accepted = listener.accept();
                if (bridge.closed.get()) {
                    accepted.close();
                    return;
                }
                accepted.setTcpNoDelay(true);
                SculkLink.LOGGER.debug("Local TCP bridge accepted connection on 127.0.0.1:{}", listener.getLocalPort());
                bridge.startSocket(accepted);
                // close() can run before startSocket stores the socket.
                if (bridge.closed.get()) {
                    accepted.close();
                }
            } catch (IOException e) {
                boolean alreadyClosed = bridge.closed.get();
                if (accepted != null) {
                    try {
                        accepted.close();
                    } catch (IOException closeError) {
                        SculkLink.LOGGER.debug("Error closing accepted bridge socket: {}", closeError.getMessage());
                    }
                }
                if (!alreadyClosed) {
                    SculkLink.LOGGER.debug("Local bridge accept ended: {}", e.getMessage());
                }
                // Close on any failure, so a READY attempt cannot keep a dead bridge.
                bridge.close();
            }
        }, "SculkLink-BridgeAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return bridge;
    }

    public int getLocalPort() {
        ServerSocket ss = serverSocket;
        return ss != null ? ss.getLocalPort() : -1;
    }

    public void setCloseListener(Runnable listener) {
        closeListener.set(listener);
        if (closed.get()) {
            runCloseListener();
        }
    }

    private void runCloseListener() {
        Runnable listener = closeListener.getAndSet(null);
        if (listener != null) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                SculkLink.LOGGER.debug("Bridge close listener failed: {}", e.getMessage());
            }
        }
    }

    private void startSocket(Socket socket) throws IOException {
        this.tcpSocket = socket;
        this.tcpOut = socket.getOutputStream();
        if (serverSocket == null) {
            registerChannelObserver();
        }
        InputStream in = socket.getInputStream();
        pumpThread = new Thread(() -> pumpTcpToWebRtc(in), "SculkLink-TcpPump");
        pumpThread.setDaemon(true);
        pumpThread.start();
    }

    private void registerChannelObserver() {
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
                OutputStream out = tcpOut;
                if (out == null) {
                    return;
                }
                try {
                    ByteBuffer data = buffer.data;
                    byte[] bytes = new byte[data.remaining()];
                    data.get(bytes);
                    out.write(bytes);
                    out.flush();
                } catch (IOException e) {
                    close();
                }
            }
        });
    }

    private void pumpTcpToWebRtc(InputStream in) {
        byte[] buf = new byte[CHUNK_SIZE];
        try {
            int read;
            while (!closed.get() && (read = in.read(buf)) != -1) {
                if (read == 0) {
                    continue;
                }
                while (!closed.get() && channel.getBufferedAmount() > MAX_BUFFERED_BYTES) {
                    Thread.sleep(5);
                }
                if (closed.get() || channel.getState() != RTCDataChannelState.OPEN) {
                    break;
                }
                ByteBuffer slice = ByteBuffer.allocateDirect(read);
                slice.put(buf, 0, read);
                slice.flip();
                channel.send(new RTCDataChannelBuffer(slice, true));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (!closed.get()) {
                SculkLink.LOGGER.debug("TCP-to-WebRTC pump stopped: {}", e.getMessage());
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
            Socket s = tcpSocket;
            if (s != null) {
                s.close();
            }
        } catch (IOException e) {
            SculkLink.LOGGER.debug("Error closing bridge TCP socket: {}", e.getMessage());
        }
        try {
            ServerSocket ss = serverSocket;
            if (ss != null) {
                ss.close();
            }
        } catch (IOException e) {
            SculkLink.LOGGER.debug("Error closing bridge server socket: {}", e.getMessage());
        }
        try {
            if (channel.getState() != RTCDataChannelState.CLOSED) {
                channel.close();
            }
        } catch (RuntimeException e) {
            SculkLink.LOGGER.debug("Error closing bridge WebRTC channel: {}", e.getMessage());
        }
        runCloseListener();
    }
}
