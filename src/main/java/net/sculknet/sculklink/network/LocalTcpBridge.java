package net.sculknet.sculklink.network;

import dev.onvoid.webrtc.RTCDataChannelBuffer;
import dev.onvoid.webrtc.RTCDataChannelObserver;
import dev.onvoid.webrtc.RTCDataChannelState;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.transport.PeerChannel;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** A writer thread drains incoming data, so a slow socket never blocks a WebRTC callback. */
public final class LocalTcpBridge implements AutoCloseable {
    private static final int CHUNK_SIZE = 16 * 1024;
    private static final long MAX_BUFFERED_BYTES = 2 * 1024 * 1024;
    private static final long MAX_QUEUED_BYTES = 8 * 1024 * 1024;
    private static final int MAX_QUEUED_MESSAGES = 8192;
    private static final long WRITE_DEADLINE_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final int ACCEPT_TIMEOUT_MS = 30_000;
    private static final byte[] END = new byte[0];
    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "SculkLink-BridgeWatchdog");
        t.setDaemon(true);
        return t;
    });

    private final PeerChannel channel;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicReference<Runnable> closeListener = new AtomicReference<>();
    private final BlockingQueue<byte[]> outbound = new LinkedBlockingQueue<>(MAX_QUEUED_MESSAGES);
    private final AtomicLong queuedBytes = new AtomicLong();
    private volatile ServerSocket serverSocket;
    private volatile Socket tcpSocket;
    private volatile boolean writerStarted;
    private volatile boolean draining;
    private volatile boolean writing;
    private volatile long writeStartedAt;
    private volatile ScheduledFuture<?> deadlineCheck;
    private int listenPort = -1;
    private Thread pumpThread;

    private LocalTcpBridge(PeerChannel channel) {
        this.channel = channel;
    }

    private static InetAddress ipv4Loopback() throws IOException {
        return InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
    }

    public static LocalTcpBridge prepareForLocalServer(PeerChannel channel, int lanPort) throws IOException {
        LocalTcpBridge bridge = new LocalTcpBridge(channel);
        Socket socket = new Socket(ipv4Loopback(), lanPort);
        socket.setTcpNoDelay(true);
        bridge.tcpSocket = socket;
        return bridge;
    }

    /** The server sees this as the remote port of the bridge connection. */
    public int sourcePort() {
        Socket socket = tcpSocket;
        return socket != null ? socket.getLocalPort() : -1;
    }

    public void startForwarding() throws IOException {
        Socket socket = tcpSocket;
        if (closed.get() || socket == null) {
            return;
        }
        startSocket(socket);
    }

    public static LocalTcpBridge listenForLocalClient(PeerChannel channel) throws IOException {
        LocalTcpBridge bridge = new LocalTcpBridge(channel);
        ServerSocket listener = new ServerSocket(0, 4, ipv4Loopback());
        bridge.serverSocket = listener;
        bridge.listenPort = listener.getLocalPort();
        try {
            listener.setSoTimeout(ACCEPT_TIMEOUT_MS);
        } catch (IOException e) {
            listener.close();
            throw e;
        }
        bridge.registerChannelObserver();
        Thread acceptThread = new Thread(() -> {
            Socket accepted = null;
            try {
                accepted = listener.accept();
                listener.close();
                if (bridge.closed.get()) {
                    accepted.close();
                    return;
                }
                accepted.setTcpNoDelay(true);
                SculkLink.LOGGER.debug("Local TCP bridge accepted connection on 127.0.0.1:{}", bridge.listenPort);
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
        return listenPort;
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
        OutputStream out = socket.getOutputStream();
        InputStream in = socket.getInputStream();
        Thread writerThread = new Thread(() -> writeQueueToTcp(out), "SculkLink-TcpWriter");
        writerThread.setDaemon(true);
        writerThread.start();
        writerStarted = true;
        deadlineCheck = WATCHDOG.scheduleWithFixedDelay(this::checkWriteDeadline, 1, 1, TimeUnit.SECONDS);
        if (closed.get()) {
            deadlineCheck.cancel(false);
        }
        if (serverSocket == null) {
            registerChannelObserver();
        }
        pumpThread = new Thread(() -> pumpTcpToWebRtc(in), "SculkLink-TcpPump");
        pumpThread.setDaemon(true);
        pumpThread.start();
    }

    private void registerChannelObserver() {
        channel.register(new RTCDataChannelObserver() {
            @Override
            public void onBufferedAmountChange(long previousAmount) {
            }

            @Override
            public void onStateChange() {
                RTCDataChannelState state = channel.state();
                if (state == RTCDataChannelState.CLOSING || state == RTCDataChannelState.CLOSED) {
                    finishThenClose();
                }
            }

            @Override
            public void onMessage(RTCDataChannelBuffer buffer) {
                if (closed.get() || draining || !writerStarted) {
                    return;
                }
                ByteBuffer data = buffer.data;
                int length = data.remaining();
                if (length == 0) {
                    return;
                }
                if (queuedBytes.get() + length > MAX_QUEUED_BYTES) {
                    overflow();
                    return;
                }
                byte[] bytes = new byte[length];
                data.get(bytes);
                queuedBytes.addAndGet(length);
                if (!outbound.offer(bytes)) {
                    overflow();
                }
            }
        });
    }

    private void overflow() {
        SculkLink.LOGGER.warn("Closing a local bridge: the local connection reads too slowly");
        close();
    }

    // Write data that already arrived, such as a disconnect reason, before closing.
    private void finishThenClose() {
        if (closed.get()) {
            return;
        }
        if (!writerStarted || !outbound.offer(END)) {
            close();
            return;
        }
        draining = true;
    }

    private void writeQueueToTcp(OutputStream out) {
        try {
            while (!closed.get()) {
                byte[] bytes = outbound.take();
                if (bytes == END) {
                    break;
                }
                queuedBytes.addAndGet(-bytes.length);
                writeStartedAt = System.nanoTime();
                writing = true;
                out.write(bytes);
                out.flush();
                writing = false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            if (!closed.get()) {
                SculkLink.LOGGER.debug("Writing to the local connection stopped: {}", e.getMessage());
            }
        } finally {
            close();
        }
    }

    // Only closing the socket ends a blocked write.
    private void checkWriteDeadline() {
        if (writing && System.nanoTime() - writeStartedAt > WRITE_DEADLINE_NANOS) {
            SculkLink.LOGGER.warn("Closing a local bridge: a write did not finish in time");
            close();
        }
    }

    private void pumpTcpToWebRtc(InputStream in) {
        byte[] buf = new byte[CHUNK_SIZE];
        try {
            int read;
            while (!closed.get() && (read = in.read(buf)) != -1) {
                if (read == 0) {
                    continue;
                }
                while (!closed.get() && channel.bufferedAmount() > MAX_BUFFERED_BYTES) {
                    Thread.sleep(5);
                }
                if (closed.get() || channel.state() != RTCDataChannelState.OPEN) {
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
            if (channel.state() == RTCDataChannelState.OPEN) {
                close();
            } else {
                finishThenClose();
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ScheduledFuture<?> check = deadlineCheck;
        if (check != null) {
            check.cancel(false);
        }
        outbound.clear();
        outbound.offer(END);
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
            if (channel.state() != RTCDataChannelState.CLOSED) {
                channel.close();
            }
        } catch (RuntimeException e) {
            SculkLink.LOGGER.debug("Error closing bridge WebRTC channel: {}", e.getMessage());
        }
        runCloseListener();
    }
}
