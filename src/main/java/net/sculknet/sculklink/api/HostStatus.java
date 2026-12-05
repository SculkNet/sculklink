package net.sculknet.sculklink.api;

import java.util.Objects;

/**
 * A snapshot of this client's host state. SculkLink creates instances. Do not call the
 * constructor: a minor API version can add components.
 *
 * @param onlineState the online hosting state
 * @param port the port that online hosting uses, or -1 when unknown
 * @param lanPublished true when the world is published. Online hosting publishes it too.
 * @param lanPort the published port, or -1 when the world is not published
 */
public record HostStatus(
    OnlineState onlineState,
    int port,
    @Experimental boolean lanPublished,
    @Experimental int lanPort
) {
    /** No world is hosted or published. */
    public static final HostStatus OFFLINE = new HostStatus(OnlineState.OFFLINE, -1, false, -1);

    public HostStatus {
        Objects.requireNonNull(onlineState, "onlineState");
    }

    /** Returns true when the host can receive join requests. */
    public boolean isOnlineReady() {
        return onlineState == OnlineState.READY;
    }

    /** SculkLink online hosting state. */
    public enum OnlineState {
        OFFLINE,
        /** Join requests cannot arrive yet. */
        STARTING,
        READY
    }
}
