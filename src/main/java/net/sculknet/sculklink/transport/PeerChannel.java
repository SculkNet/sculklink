package net.sculknet.sculklink.transport;

import dev.onvoid.webrtc.RTCDataChannel;
import dev.onvoid.webrtc.RTCDataChannelBuffer;
import dev.onvoid.webrtc.RTCDataChannelObserver;
import dev.onvoid.webrtc.RTCDataChannelState;
import net.sculknet.sculklink.SculkLink;

import java.util.concurrent.Executor;

/** Safe to call after release. Only the owning peer disposes it. */
public final class PeerChannel {
    private final RTCDataChannel channel;
    private final NativeGuard guard;
    private volatile boolean observed;

    PeerChannel(RTCDataChannel channel, Executor releaseExecutor) {
        this.channel = channel;
        this.guard = new NativeGuard(releaseExecutor, this::releaseNative);
    }

    public void register(RTCDataChannelObserver observer) {
        if (guard.enter()) {
            try {
                observed = true;
                channel.registerObserver(observer);
            } finally {
                guard.exit();
            }
        }
    }

    public RTCDataChannelState state() {
        if (!guard.enter()) {
            return RTCDataChannelState.CLOSED;
        }
        try {
            return channel.getState();
        } finally {
            guard.exit();
        }
    }

    public long bufferedAmount() {
        if (!guard.enter()) {
            return 0;
        }
        try {
            return channel.getBufferedAmount();
        } finally {
            guard.exit();
        }
    }

    public void send(RTCDataChannelBuffer buffer) throws Exception {
        if (!guard.enter()) {
            throw new IllegalStateException("The data channel is closed");
        }
        try {
            channel.send(buffer);
        } finally {
            guard.exit();
        }
    }

    public void close() {
        if (guard.enter()) {
            try {
                channel.close();
            } finally {
                guard.exit();
            }
        }
    }

    void dispose() {
        guard.release();
    }

    private void releaseNative() {
        try {
            channel.close();
            if (observed) {
                channel.unregisterObserver();
            }
        } catch (RuntimeException e) {
            SculkLink.LOGGER.debug("Error closing a WebRTC data channel: {}", e.getMessage());
        }
        try {
            channel.dispose();
        } catch (RuntimeException e) {
            SculkLink.LOGGER.debug("Error disposing a WebRTC data channel: {}", e.getMessage());
        }
    }
}
