package net.sculknet.sculklink.api;

import java.util.Set;
import java.util.UUID;

/** An open host discovery. It holds a relay connection until it is closed. */
@Experimental
public interface HostDiscovery extends AutoCloseable {
    /** Returns the queried profiles. */
    Set<UUID> queriedProfiles();

    /** Returns an unmodifiable snapshot of the queried profiles that are known to host now. */
    Set<UUID> onlineHosts();

    /** Returns true until {@link #close()} is called. */
    boolean isOpen();

    /** Stops the discovery. After this returns on the client thread, no more listener calls happen. */
    @Override
    void close();
}
