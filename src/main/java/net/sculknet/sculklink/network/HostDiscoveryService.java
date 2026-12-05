package net.sculknet.sculklink.network;

import net.sculknet.sculklink.ClientThread;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.api.HostDiscovery;
import net.sculknet.sculklink.api.HostDiscoveryListener;
import net.sculknet.sculklink.api.SculkLinkApi;
import net.sculknet.sculklink.api.SculkLinkException;
import net.sculknet.sculklink.api.SculkLinkException.Reason;
import net.sculknet.sculklink.signaling.Failures;
import net.sculknet.sculklink.signaling.HandshakeCrypto;
import net.sculknet.sculklink.signaling.PeerMessage;
import net.sculknet.sculklink.signaling.SignalingClient;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class HostDiscoveryService implements AutoCloseable {
    private static final long CACHE_NANOS = TimeUnit.SECONDS.toNanos(45);
    private final SignalingClient signalingClient;
    private final Set<Handle> openHandles = ConcurrentHashMap.newKeySet();
    private final Object lock = new Object();
    private boolean shutdown;
    // cache, recentQueries, and cacheOwner are guarded by lock.
    private final Map<UUID, CachedState> cache = new HashMap<>();
    private final Map<String, Long> recentQueries = new HashMap<>();
    private UUID cacheOwner;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SculkLink-Discovery");
        t.setDaemon(true);
        return t;
    });

    public HostDiscoveryService(SignalingClient signalingClient) {
        this.signalingClient = signalingClient;
        this.signalingClient.addPeerSignalListener(this::onPeerSignal);
    }

    public HostDiscovery find(Collection<UUID> profileIds, HostDiscoveryListener listener) {
        Objects.requireNonNull(profileIds, "profileIds");
        Objects.requireNonNull(listener, "listener");
        UUID localProfileId = signalingClient.getLocalProfileId();
        Set<UUID> queried = new LinkedHashSet<>();
        for (UUID id : profileIds) {
            if (id != null && !id.equals(localProfileId)) {
                queried.add(id);
            }
        }
        if (queried.size() > SculkLinkApi.MAX_DISCOVERY_PROFILES) {
            throw new IllegalArgumentException(
                "At most " + SculkLinkApi.MAX_DISCOVERY_PROFILES + " profiles per discovery, got " + queried.size());
        }
        Handle handle = new Handle(Set.copyOf(queried), listener);
        boolean rejected;
        synchronized (lock) {
            if (!Objects.equals(cacheOwner, localProfileId)) {
                cacheOwner = localProfileId;
                cache.clear();
                recentQueries.clear();
            }
            rejected = shutdown;
            if (!rejected) {
                openHandles.add(handle);
            }
        }
        if (rejected) {
            handle.end(Reason.SHUTDOWN, "SculkLink shut down", null);
            return handle;
        }
        handle.start();
        return handle;
    }

    @Override
    public void close() {
        List<Handle> handles;
        synchronized (lock) {
            shutdown = true;
            handles = List.copyOf(openHandles);
        }
        for (Handle handle : handles) {
            handle.end(Reason.SHUTDOWN, "SculkLink shut down", null);
        }
    }

    private void onPeerSignal(UUID fromProfileId, PeerMessage message) {
        boolean online;
        String qid = null;
        if (message instanceof PeerMessage.HostOnline hostOnline) {
            online = true;
            qid = hostOnline.qid();
        } else if (message instanceof PeerMessage.HostOffline) {
            online = false;
        } else {
            return;
        }
        // One lock for cache and dispatch, so a new discovery cannot miss a change.
        synchronized (lock) {
            long now = System.nanoTime();
            if (qid != null && !isKnownQuery(qid, now)) {
                return;
            }
            if (cache.containsKey(fromProfileId)
                || openHandles.stream().anyMatch(handle -> handle.queried.contains(fromProfileId))) {
                cache.put(fromProfileId, new CachedState(online, now));
            }
            for (Handle handle : openHandles) {
                handle.onHostSignal(fromProfileId, online);
            }
        }
    }

    // Call while holding lock.
    private boolean isKnownQuery(String qid, long now) {
        Long sentAt = recentQueries.get(qid);
        return sentAt != null && now - sentAt < CACHE_NANOS
            || openHandles.stream().anyMatch(handle -> handle.queryId.equals(qid));
    }

    private Set<UUID> applyCache(Handle handle) {
        synchronized (lock) {
            long now = System.nanoTime();
            recentQueries.values().removeIf(sentAt -> now - sentAt >= CACHE_NANOS);
            Set<UUID> stale = new LinkedHashSet<>();
            for (UUID id : handle.queried) {
                CachedState state = cache.get(id);
                if (state == null || now - state.at() >= CACHE_NANOS) {
                    stale.add(id);
                } else if (state.online()) {
                    handle.onHostSignal(id, true);
                }
            }
            if (!stale.isEmpty()) {
                recentQueries.put(handle.queryId, now);
            }
            return stale;
        }
    }

    private void rememberQueried(UUID owner, Set<UUID> profiles, long sentAt) {
        synchronized (lock) {
            if (!Objects.equals(cacheOwner, owner)) {
                return;
            }
            for (UUID id : profiles) {
                CachedState state = cache.get(id);
                if (state == null || state.at() - sentAt < 0) {
                    cache.put(id, new CachedState(false, sentAt));
                }
            }
        }
    }

    private record CachedState(boolean online, long at) {
    }

    private final class Handle implements HostDiscovery {
        final String id = UUID.randomUUID().toString();
        final String queryId = HandshakeCrypto.randomId();
        final Set<UUID> queried;
        final HostDiscoveryListener listener;
        final CompletableFuture<Void> readyFuture = new CompletableFuture<>();
        final Set<UUID> onlineHosts = ConcurrentHashMap.newKeySet();

        // Guarded by this handle's monitor.
        private boolean open = true;
        private boolean readySettled;
        private boolean relayHeld;

        Handle(Set<UUID> queried, HostDiscoveryListener listener) {
            this.queried = queried;
            this.listener = listener;
        }

        String relayLease() {
            return "discovery-" + id;
        }

        void start() {
            String token = signalingClient.getAccessToken();
            if (signalingClient.getLocalProfileId() == null || token == null || token.isBlank()) {
                end(Reason.NOT_SIGNED_IN, "No signed-in Minecraft account", null);
                return;
            }
            UUID owner = signalingClient.getLocalProfileId();
            Set<UUID> stale = applyCache(this);
            CompletableFuture<Void> relayReady;
            synchronized (this) {
                if (!open) {
                    return;
                }
                // Acquire inside the monitor so end() cannot release the lease first.
                relayHeld = true;
                relayReady = signalingClient.acquireRelay(relayLease());
            }
            relayReady.whenCompleteAsync((ignored, err) -> {
                if (err != null) {
                    fail(Failures.toApiError(err, Reason.SIGNALING_UNAVAILABLE, "Could not reach the SculkLink relay"));
                    return;
                }
                if (!isOpen()) {
                    return;
                }
                // Send outside the monitor so close() never waits for it.
                long sentAt = System.nanoTime();
                CompletableFuture<Void> send = stale.isEmpty()
                    ? CompletableFuture.completedFuture(null)
                    : signalingClient.sendClientMessage(stale, new PeerMessage.HostQuery(queryId));
                send.whenComplete((sent, sendErr) -> {
                    if (sendErr != null) {
                        fail(Failures.toApiError(sendErr, Reason.SIGNALING_UNAVAILABLE, "Could not send the host queries"));
                        return;
                    }
                    rememberQueried(owner, stale, sentAt);
                    ClientThread.post(() -> {
                        synchronized (this) {
                            if (!open || readySettled) {
                                return;
                            }
                            readySettled = true;
                        }
                        readyFuture.complete(null);
                    });
                    SculkLink.LOGGER.debug("Discovery {} sent {} host queries", id, stale.size());
                });
            }, worker);
        }

        private void fail(SculkLinkException error) {
            end(error.reason(), error.getMessage(), error);
        }

        void onHostSignal(UUID fromProfileId, boolean online) {
            if (!queried.contains(fromProfileId) || !isOpen()) {
                return;
            }
            boolean changed = online ? onlineHosts.add(fromProfileId) : onlineHosts.remove(fromProfileId);
            if (!changed) {
                return;
            }
            // Check again here, so no call follows a close() on the client thread.
            ClientThread.post(() -> {
                if (!isOpen()) {
                    return;
                }
                try {
                    if (online) {
                        listener.hostOnline(fromProfileId);
                    } else {
                        listener.hostOffline(fromProfileId);
                    }
                } catch (RuntimeException e) {
                    SculkLink.LOGGER.warn("Host discovery listener failed", e);
                }
            });
        }

        void end(Reason reason, String message, Throwable cause) {
            boolean releaseRelay;
            SculkLinkException failure = null;
            synchronized (this) {
                if (!open) {
                    return;
                }
                open = false;
                releaseRelay = relayHeld;
                relayHeld = false;
                if (!readySettled) {
                    readySettled = true;
                    failure = new SculkLinkException(reason, message, cause);
                }
            }
            openHandles.remove(this);
            if (releaseRelay) {
                signalingClient.releaseRelay(relayLease());
            }
            if (failure != null) {
                SculkLinkException error = failure;
                ClientThread.post(() -> readyFuture.completeExceptionally(error));
            }
        }

        @Override
        public CompletionStage<Void> ready() {
            return readyFuture.minimalCompletionStage();
        }

        @Override
        public Set<UUID> queriedProfiles() {
            return queried;
        }

        @Override
        public Set<UUID> onlineHosts() {
            return Set.copyOf(onlineHosts);
        }

        @Override
        public synchronized boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            end(Reason.CANCELLED, "The discovery was closed", null);
        }
    }
}
