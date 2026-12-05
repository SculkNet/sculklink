package net.sculknet.sculklink.mojang;

import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.api.AccessDecision;
import net.sculknet.sculklink.api.AccessPolicy;
import net.sculknet.sculklink.mojang.FriendModels.ActionResult;
import net.sculknet.sculklink.mojang.FriendModels.FriendData;
import net.sculknet.sculklink.mojang.FriendModels.FriendDto;
import net.sculknet.sculklink.mojang.FriendModels.FriendUpdate;
import net.sculknet.sculklink.mojang.FriendModels.PresenceStatus;
import net.sculknet.sculklink.mojang.FriendModels.PresenceStatusDto;
import net.sculknet.sculklink.signaling.PeerMessage;
import net.sculknet.sculklink.signaling.SignalingClient;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public final class FriendsManager implements AutoCloseable {
    private static final long MAX_SNAPSHOT_AGE_MS = 10 * 60 * 1000L;

    private final FriendsApiClient apiClient;
    private final SignalingClient signalingClient;
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "SculkLink-Friends");
        t.setDaemon(true);
        return t;
    });

    private volatile FriendData friendData = FriendData.empty();
    // Wall clock, so time in system sleep counts. 0 means never.
    private volatile long confirmedAt;
    // Removals that no fetch has confirmed. True once Mojang answered the removal request.
    private final Map<UUID, Boolean> localRemovals = new ConcurrentHashMap<>();
    // The value changes with each push, so an older fetch cannot lift a newer denial.
    private final Map<UUID, Long> pushedRemovals = new ConcurrentHashMap<>();
    private final AtomicLong pushedRemovalCount = new AtomicLong();
    private final Map<UUID, PresenceStatusDto> presenceMap = new ConcurrentHashMap<>();
    private final Set<UUID> signaledHostingProfiles = ConcurrentHashMap.newKeySet();
    // Guards pushed removals and the cache writes that check them, so no write undoes a removal.
    private final Object cacheLock = new Object();
    private final List<Runnable> changeListeners = new CopyOnWriteArrayList<>();
    private volatile PresenceStatus localStatus = PresenceStatus.ONLINE;
    private volatile Boolean friendsEnabled;
    private volatile boolean initialLoadComplete;
    private volatile boolean started;

    public FriendsManager(FriendsApiClient apiClient, SignalingClient signalingClient) {
        this.apiClient = apiClient;
        this.signalingClient = signalingClient;

        this.signalingClient.addPresenceListener(dto -> {
            updatePresenceEntry(dto);
            notifyChanged();
        });
        this.signalingClient.addFriendListener(this::onFriendPushUpdate);
        this.signalingClient.addPeerSignalListener(this::onPeerHostSignal);
    }

    public void start() {
        if (started) {
            return;
        }
        started = true;
        signalingClient.start();
        poller.scheduleAtFixedRate(this::pollOnce, 2, 30, TimeUnit.SECONDS);
    }

    public void addChangeListener(Runnable listener) {
        changeListeners.add(listener);
    }

    public void removeChangeListener(Runnable listener) {
        changeListeners.remove(listener);
    }

    public boolean isInitialLoading() {
        return !initialLoadComplete;
    }

    public boolean isFriendsEnabled() {
        return Boolean.TRUE.equals(friendsEnabled);
    }

    public boolean needsOptIn() {
        return Boolean.FALSE.equals(friendsEnabled);
    }

    public boolean isFriend(UUID profileId) {
        if (profileId == null || pushedRemovals.containsKey(profileId)) {
            return false;
        }
        for (FriendDto friend : friendData.friends()) {
            if (friend.profileId().equals(profileId)) {
                return true;
            }
        }
        return false;
    }

    public String getFriendName(UUID profileId) {
        if (profileId == null) {
            return null;
        }
        for (FriendDto friend : friendData.friends()) {
            if (friend.profileId().equals(profileId)) {
                return friend.name();
            }
        }
        return null;
    }

    public String admittedFriendName(UUID profileId) {
        if (profileId == null || localRemovals.containsKey(profileId) || pushedRemovals.containsKey(profileId)) {
            return null;
        }
        long confirmed = confirmedAt;
        long age = System.currentTimeMillis() - confirmed;
        if (confirmed == 0 || age < 0 || age > MAX_SNAPSHOT_AGE_MS) {
            return null;
        }
        return getFriendName(profileId);
    }

    public UUID getProfileIdFromPmid(UUID pmid) {
        if (pmid == null) {
            return null;
        }
        for (PresenceStatusDto dto : presenceMap.values()) {
            if (pmid.equals(dto.pmid())) {
                return dto.profileId();
            }
        }
        return null;
    }

    public boolean isFriendsPmid(UUID pmid) {
        UUID profileId = getProfileIdFromPmid(pmid);
        return profileId != null && isFriend(profileId);
    }

    public CompletableFuture<ActionResult> enableFriendsAsync() {
        return setFriendsEnabledAsync(true);
    }

    public CompletableFuture<ActionResult> setFriendsEnabledAsync(boolean enabled) {
        return CompletableFuture.supplyAsync(() -> {
            ActionResult result = apiClient.updateFriendSettings(enabled, enabled);
            if (result == ActionResult.SUCCESS) {
                friendsEnabled = enabled;
                if (enabled) {
                    signalingClient.start();
                    pollOnce();
                } else {
                    friendData = FriendData.empty();
                    presenceMap.clear();
                    notifyChanged();
                }
            }
            return result;
        }, poller);
    }

    public FriendData getFriendData() {
        return friendData;
    }

    public PresenceStatus getPresence(UUID profileId) {
        PresenceStatusDto dto = presenceMap.get(profileId);
        if (dto == null || dto.status() == PresenceStatus.OFFLINE) {
            return PresenceStatus.OFFLINE;
        }
        if (signaledHostingProfiles.contains(profileId)) {
            return PresenceStatus.PLAYING_HOSTED_SERVER;
        }
        return dto.status();
    }

    public PresenceStatusDto getPresenceDto(UUID profileId) {
        return presenceMap.get(profileId);
    }

    public List<UUID> announcementTargets(AccessPolicy policy) {
        List<UUID> targets = new java.util.ArrayList<>();
        if (policy == null) {
            return targets;
        }
        for (PresenceStatusDto dto : presenceMap.values()) {
            UUID profileId = dto.profileId();
            if (profileId != null && dto.status() != PresenceStatus.OFFLINE && isFriend(profileId) && policyAllows(policy, profileId)) {
                targets.add(profileId);
            }
        }
        return targets;
    }

    public void broadcastHostOffline(AccessPolicy policy) {
        List<UUID> targets = announcementTargets(policy);
        if (!targets.isEmpty()) {
            signalingClient.sendClientMessage(targets, new PeerMessage.HostOffline()).whenComplete((sent, err) -> {
                if (err != null) {
                    SculkLink.LOGGER.debug("Could not announce that hosting stopped: {}", err.getMessage());
                }
            });
        }
    }

    private static boolean policyAllows(AccessPolicy policy, UUID profileId) {
        try {
            AccessDecision decision = policy.check(profileId);
            return decision != null && decision.isAllowed();
        } catch (RuntimeException e) {
            SculkLink.LOGGER.warn("Access policy failed for {}; skipping host announcement", profileId, e);
            return false;
        }
    }

    public List<UUID> hostingCandidates() {
        List<UUID> candidates = new java.util.ArrayList<>();
        for (PresenceStatusDto dto : presenceMap.values()) {
            if (dto.profileId() != null && canBeHosting(dto.status()) && isFriend(dto.profileId())) {
                candidates.add(dto.profileId());
            }
        }
        return candidates;
    }

    public void clearSignaledHosting() {
        if (!signaledHostingProfiles.isEmpty()) {
            signaledHostingProfiles.clear();
            notifyChanged();
        }
    }

    public void onDiscoveredHost(UUID profileId, boolean online) {
        if (profileId == null) {
            return;
        }
        boolean changed;
        synchronized (cacheLock) {
            if (!isFriend(profileId)) {
                return;
            }
            changed = online ? signaledHostingProfiles.add(profileId) : signaledHostingProfiles.remove(profileId);
        }
        if (changed) {
            notifyChanged();
        }
    }

    private static boolean canBeHosting(PresenceStatus status) {
        return status == PresenceStatus.PLAYING_OFFLINE || status == PresenceStatus.PLAYING_HOSTED_SERVER;
    }

    // Announcements only. The discovery that sent a query checks its replies.
    private void onPeerHostSignal(UUID fromProfileId, PeerMessage message) {
        boolean online = message instanceof PeerMessage.HostOnline announcement && announcement.qid() == null;
        if (!online && !(message instanceof PeerMessage.HostOffline)) {
            return;
        }
        boolean changed;
        synchronized (cacheLock) {
            if (!isFriend(fromProfileId)) {
                return;
            }
            changed = online ? signaledHostingProfiles.add(fromProfileId) : signaledHostingProfiles.remove(fromProfileId);
        }
        if (changed) {
            SculkLink.LOGGER.info(online ? "Friend {} signaled active P2P host" : "Friend {} signaled P2P host stopped", fromProfileId);
            notifyChanged();
        }
    }

    public void setLocalStatus(PresenceStatus status) {
        if (status == null || status == localStatus) {
            return;
        }
        localStatus = status;
        poller.execute(() -> pushPresenceOnly(true));
    }

    public CompletableFuture<Void> refreshAsync() {
        return CompletableFuture.runAsync(this::pollOnce, poller);
    }

    public CompletableFuture<Void> refreshPresenceAsync() {
        return CompletableFuture.runAsync(() -> pushPresenceOnly(false), poller);
    }

    public CompletableFuture<ActionResult> sendFriendRequestAsync(String username) {
        return CompletableFuture.supplyAsync(() -> {
            ActionResult result = apiClient.sendFriendRequestByName(username);
            if (result == ActionResult.SUCCESS) {
                pollOnce();
            }
            return result;
        }, poller);
    }

    public CompletableFuture<ActionResult> acceptFriendRequestAsync(UUID profileId) {
        return CompletableFuture.supplyAsync(() -> {
            ActionResult result = apiClient.acceptFriendRequest(profileId);
            if (result == ActionResult.SUCCESS) {
                pollOnce();
            }
            return result;
        }, poller);
    }

    public CompletableFuture<ActionResult> removeOrDeclineFriendAsync(UUID profileId) {
        // Deny before Mojang answers.
        localRemovals.put(profileId, false);
        return CompletableFuture.supplyAsync(() -> {
            ActionResult result = apiClient.removeOrDeclineFriend(profileId);
            localRemovals.put(profileId, true);
            if (result == ActionResult.SUCCESS) {
                presenceMap.remove(profileId);
            }
            // A failed removal also needs a new list before the player is admitted again.
            pollOnce();
            return result;
        }, poller);
    }

    private void pollOnce() {
        try {
            if (friendsEnabled == null) {
                friendsEnabled = apiClient.fetchFriendsEnabled();
            }
            if (Boolean.FALSE.equals(friendsEnabled)) {
                initialLoadComplete = true;
                notifyChanged();
                return;
            }
            long requestedAt = System.currentTimeMillis();
            Map<UUID, Long> removedBefore = Map.copyOf(pushedRemovals);
            if (!removedBefore.isEmpty()) {
                // An unchanged answer would repeat the list from before the removal.
                apiClient.forgetFriendsTag();
            }
            apiClient.fetchFriends().ifPresent(updated -> {
                friendData = updated;
                confirmedAt = requestedAt;
                localRemovals.values().removeIf(answered -> answered);
                for (FriendDto friend : updated.friends()) {
                    Long removal = removedBefore.get(friend.profileId());
                    if (removal != null) {
                        pushedRemovals.remove(friend.profileId(), removal);
                    }
                }
            });
            initialLoadComplete = true;
            pushPresenceOnly(false);
            notifyChanged();
        } catch (Exception e) {
            initialLoadComplete = true;
            SculkLink.LOGGER.warn("Error polling Mojang friends", e);
        }
    }

    private void pushPresenceOnly(boolean force) {
        try {
            PresenceStatus effective = SculkLink.getConfig().sharePresence ? localStatus : PresenceStatus.OFFLINE;
            List<PresenceStatusDto> list = apiClient.updatePresence(effective, force);
            for (PresenceStatusDto dto : list) {
                updatePresenceEntry(dto);
            }
            notifyChanged();
        } catch (Exception e) {
            SculkLink.LOGGER.warn("Error updating Mojang presence", e);
        }
    }

    private void updatePresenceEntry(PresenceStatusDto dto) {
        synchronized (cacheLock) {
            if (pushedRemovals.containsKey(dto.profileId())) {
                return;
            }
            PresenceStatusDto previous = presenceMap.put(dto.profileId(), dto);
            if (dto.status() == PresenceStatus.OFFLINE) {
                signaledHostingProfiles.remove(dto.profileId());
            } else if (previous != null && canBeHosting(previous.status()) && !canBeHosting(dto.status())) {
                signaledHostingProfiles.remove(dto.profileId());
            }
        }
    }

    private void onFriendPushUpdate(FriendUpdate update) {
        FriendDto dto = update.friendDto();
        SculkLink.LOGGER.info("Received Mojang friend update: {} ({})", dto.name(), update.updateType());
        switch (update.updateType()) {
            case ADD -> net.sculknet.sculklink.ui.SculkFriendToast.showRequestReceived(dto.profileId(), dto.name());
            case ACCEPT -> net.sculknet.sculklink.ui.SculkFriendToast.showFriendAdded(dto.profileId(), dto.name());
            case REMOVE -> denyRemovedFriend(dto.profileId());
            default -> {
            }
        }
        refreshAsync();
    }

    private void denyRemovedFriend(UUID profileId) {
        synchronized (cacheLock) {
            pushedRemovals.put(profileId, pushedRemovalCount.incrementAndGet());
            presenceMap.remove(profileId);
            signaledHostingProfiles.remove(profileId);
        }
        notifyChanged();
    }

    private void notifyChanged() {
        for (Runnable listener : changeListeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                SculkLink.LOGGER.debug("Friends change listener threw: {}", e.getMessage());
            }
        }
    }

    @Override
    public void close() {
        try {
            apiClient.updatePresence(PresenceStatus.OFFLINE);
        } catch (RuntimeException e) {
            SculkLink.LOGGER.debug("Failed to send offline presence on shutdown: {}", e.getMessage());
        }
        poller.shutdownNow();
    }
}
