package net.sculknet.sculklink.api;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;

/** An open host discovery. It holds a relay connection until it is closed. */
@Experimental
public interface HostDiscovery extends AutoCloseable {
    /**
     * Completes when the initial queries are sent, even if the discovery was closed right after the
     * send. Fails with NOT_SIGNED_IN, AUTH_FAILED, SIGNALING_UNAVAILABLE, CANCELLED, or SHUTDOWN, and
     * the discovery is then closed.
     */
    CompletionStage<Void> ready();

    /** Returns the queried profiles. */
    Set<UUID> queriedProfiles();

    /**
     * Returns the profiles last known to host. The set is unmodifiable and can be stale, because a
     * host might not announce that it stopped. Start a new discovery to refresh it.
     */
    Set<UUID> onlineHosts();

    /** Returns true until the discovery is closed or {@link #ready()} fails. */
    boolean isOpen();

    /** Stops the discovery. After this returns on the client thread, no more listener calls happen. */
    @Override
    void close();
}
