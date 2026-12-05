package net.sculknet.sculklink.api;

import java.net.InetSocketAddress;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** One outgoing join attempt. Close it when you no longer need it. */
public interface JoinAttempt extends AutoCloseable {
    /** Returns the profile UUID of the host. */
    UUID hostProfileId();

    /**
     * Completes with a loopback address when the tunnel is ready. Minecraft login has not happened
     * yet: connect Minecraft to the address. Fails with {@link SculkLinkException} when the attempt
     * ends first. Cancelling this future closes the attempt.
     */
    CompletableFuture<InetSocketAddress> ready();

    /** Completes when the attempt has ended and its resources are released. It never fails. */
    CompletableFuture<Void> closed();

    /** Returns the current state. */
    State state();

    /** Cancels a pending attempt, which fails with CANCELLED, or closes an open tunnel. */
    @Override
    void close();

    /** The state of a join attempt. */
    enum State {
        CONNECTING,
        READY,
        CLOSED
    }
}
