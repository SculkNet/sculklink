package net.sculknet.sculklink;

import net.sculknet.sculklink.api.AccessPolicy;
import net.sculknet.sculklink.api.HostDiscovery;
import net.sculknet.sculklink.api.HostDiscoveryListener;
import net.sculknet.sculklink.api.HostOptions;
import net.sculknet.sculklink.api.HostStatus;
import net.sculknet.sculklink.api.JoinAttempt;
import net.sculknet.sculklink.api.Registration;
import net.sculknet.sculklink.api.SculkLinkApi;
import net.sculknet.sculklink.transport.P2pHostSession;
import net.sculknet.sculklink.network.P2pClientConnector;
import net.sculknet.sculklink.network.HostDiscoveryService;

import java.util.Collection;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

final class SculkLinkApiImpl implements SculkLinkApi {
    private final P2pHostSession hostSession;
    private final P2pClientConnector clientConnector;
    private final HostDiscoveryService hostDiscoveryService;

    SculkLinkApiImpl(P2pHostSession hostSession, P2pClientConnector clientConnector, HostDiscoveryService hostDiscoveryService) {
        this.hostSession = hostSession;
        this.clientConnector = clientConnector;
        this.hostDiscoveryService = hostDiscoveryService;
    }

    @Override
    public int apiVersionMajor() {
        return API_VERSION_MAJOR;
    }

    @Override
    public int apiVersionMinor() {
        return API_VERSION_MINOR;
    }

    @Override
    public CompletionStage<HostStatus> startHosting(HostOptions options, AccessPolicy accessPolicy) {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(accessPolicy, "accessPolicy");
        return hostSession.startHosting(options, accessPolicy).minimalCompletionStage();
    }

    @Override
    public void stopOnlineHosting() {
        hostSession.stopHosting();
    }

    @Override
    public HostStatus hostStatus() {
        return hostSession.hostStatus();
    }

    @Override
    public Registration onHostStatusChanged(Consumer<HostStatus> listener) {
        return hostSession.addStatusListener(Objects.requireNonNull(listener, "listener"));
    }

    @Override
    public JoinAttempt prepareJoin(UUID hostProfileId) {
        Objects.requireNonNull(hostProfileId, "hostProfileId");
        return clientConnector.prepareJoin(hostProfileId);
    }

    @Override
    public HostDiscovery findOnlineHosts(Collection<UUID> profileIds, HostDiscoveryListener listener) {
        Objects.requireNonNull(profileIds, "profileIds");
        Objects.requireNonNull(listener, "listener");
        return hostDiscoveryService.find(profileIds, listener);
    }
}
