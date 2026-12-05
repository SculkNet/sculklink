package net.sculknet.sculklink.api;

import java.util.Objects;

/** An immutable snapshot of this client's host state. */
public final class HostStatus {
    /** No world is hosted or published. */
    public static final HostStatus OFFLINE = new HostStatus(OnlineState.OFFLINE, -1, false, -1);

    private final OnlineState onlineState;
    private final int port;
    private final boolean lanPublished;
    private final int lanPort;

    private HostStatus(OnlineState onlineState, int port, boolean lanPublished, int lanPort) {
        this.onlineState = Objects.requireNonNull(onlineState, "onlineState");
        this.port = port;
        this.lanPublished = lanPublished;
        this.lanPort = lanPort;
    }

    /** Used by SculkLink. Experimental because it takes the experimental LAN fields. */
    @Experimental
    public static HostStatus of(OnlineState onlineState, int port, boolean lanPublished, int lanPort) {
        return new HostStatus(onlineState, port, lanPublished, lanPort);
    }

    /** Returns the online hosting state. */
    public OnlineState onlineState() {
        return onlineState;
    }

    /** Returns the port that online hosting uses, or -1 when unknown. */
    public int port() {
        return port;
    }

    /** Returns true when the world is published. Online hosting publishes it too. */
    @Experimental
    public boolean lanPublished() {
        return lanPublished;
    }

    /** Returns the published port, or -1 when the world is not published. */
    @Experimental
    public int lanPort() {
        return lanPort;
    }

    /** Returns true when the host can receive join requests. */
    public boolean isOnlineReady() {
        return onlineState == OnlineState.READY;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof HostStatus other)) {
            return false;
        }
        return port == other.port
            && lanPublished == other.lanPublished
            && lanPort == other.lanPort
            && onlineState == other.onlineState;
    }

    @Override
    public int hashCode() {
        return Objects.hash(onlineState, port, lanPublished, lanPort);
    }

    @Override
    public String toString() {
        return "HostStatus[onlineState=" + onlineState + ", port=" + port
            + ", lanPublished=" + lanPublished + ", lanPort=" + lanPort + "]";
    }

    /** SculkLink online hosting state. */
    public enum OnlineState {
        OFFLINE,
        /** Join requests cannot arrive yet. */
        STARTING,
        READY
    }
}
