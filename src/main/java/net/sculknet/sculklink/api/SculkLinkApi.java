package net.sculknet.sculklink.api;

import net.sculknet.sculklink.ApiAccess;

import java.util.Collection;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/** The SculkLink client API. The package documentation has the shared rules. */
public interface SculkLinkApi {
    /** The mod ID on Fabric and NeoForge. */
    String MOD_ID = "sculklink";

    /** Compile-time major version. Use {@link #apiVersionMajor()} for the installed version. */
    int API_VERSION_MAJOR = 1;

    /** Compile-time minor version. Use {@link #apiVersionMinor()} for the installed version. */
    int API_VERSION_MINOR = 0;

    /** The compile-time version as {@code major.minor}. */
    String API_VERSION = API_VERSION_MAJOR + "." + API_VERSION_MINOR;

    /** The most profiles that one {@link #findOnlineHosts} call accepts. */
    int MAX_DISCOVERY_PROFILES = 256;

    /** Returns the API. Throws {@code IllegalStateException} before client initialization ends. */
    static SculkLinkApi get() {
        SculkLinkApi api = ApiAccess.get();
        if (api == null) {
            throw new IllegalStateException("SculkLink API is not initialized");
        }
        return api;
    }

    /** Returns true when {@link #get()} returns the API. */
    static boolean isAvailable() {
        return ApiAccess.get() != null;
    }

    /** Returns the major API version of the installed SculkLink. */
    int apiVersionMajor();

    /** Returns the minor API version of the installed SculkLink. */
    int apiVersionMinor();

    /**
     * Starts online hosting of the open single-player world, and publishes the world if needed. A
     * published world keeps its port, game mode, and commands setting. Completes with a
     * {@link HostStatus.OnlineState#READY} status. The access policy applies until hosting stops.
     * UPnP port mapping follows the user's configuration.
     *
     * <p>If SculkLink publishes the world, only the host and SculkLink guests can log in, and the
     * port closes when hosting ends. An existing LAN publication stays open, and while hosting is
     * active its players must pass the policy.
     *
     * <p>Fails with NOT_SIGNED_IN, NO_WORLD, ALREADY_HOSTING, PUBLISH_FAILED, SIGNALING_UNAVAILABLE,
     * AUTH_FAILED, or STOPPED. After ALREADY_HOSTING the existing session stays active.
     *
     * @throws NullPointerException if an argument is null
     */
    CompletionStage<HostStatus> startHosting(HostOptions options, AccessPolicy accessPolicy);

    /**
     * Stops online hosting, disconnects SculkLink guests, and closes a port that was opened for online
     * hosting. A LAN publication that the user asked for stays. A pending {@link #startHosting} fails
     * with STOPPED. Any mod can call this, because hosting is shared.
     */
    void stopOnlineHosting();

    /** Returns the current host status. */
    HostStatus hostStatus();

    /**
     * Calls the listener with the current status soon after registration, then after each change, in
     * order. No calls happen after the registration is closed on the client thread. Listener errors
     * are logged.
     */
    Registration onHostStatusChanged(Consumer<HostStatus> listener);

    /**
     * Starts a join to the host. The client has one join attempt, so this closes the previous one.
     * <p>{@link JoinAttempt#ready()} fails with NOT_SIGNED_IN, SIGNALING_UNAVAILABLE, TIMEOUT,
     * REJECTED, AUTH_FAILED, CONNECTION_FAILED, CANCELLED, SUPERSEDED, or SHUTDOWN.
     */
    JoinAttempt prepareJoin(UUID hostProfileId);

    /**
     * Asks which of at most {@link #MAX_DISCOVERY_PROFILES} profiles host a world that this client
     * can join. A missing reply does not mean that a player is offline. Null entries, duplicates,
     * and the local profile are ignored. Start a new discovery when your list changes.
     */
    @Experimental
    HostDiscovery findOnlineHosts(Collection<UUID> profileIds, HostDiscoveryListener listener);
}
