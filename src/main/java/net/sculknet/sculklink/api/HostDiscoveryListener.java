package net.sculknet.sculklink.api;

import java.util.UUID;

/** Receives host discovery results on the client thread. */
@Experimental
public interface HostDiscoveryListener {
    /** A queried profile hosts a world that allows this client. */
    void hostOnline(UUID profileId);

    /** A queried profile announced that it stopped hosting. */
    default void hostOffline(UUID profileId) {
    }
}
