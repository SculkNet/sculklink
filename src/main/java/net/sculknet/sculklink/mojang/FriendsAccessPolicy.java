package net.sculknet.sculklink.mojang;

import net.sculknet.sculklink.api.AccessDecision;
import net.sculknet.sculklink.api.AccessPolicy;

import java.util.UUID;

/** Runs on any thread, so it reads only volatile and concurrent state. */
public final class FriendsAccessPolicy implements AccessPolicy {
    private final FriendsManager friendsManager;

    public FriendsAccessPolicy(FriendsManager friendsManager) {
        this.friendsManager = friendsManager;
    }

    @Override
    public AccessDecision check(UUID profileId) {
        String name = friendsManager.admittedFriendName(profileId);
        return name != null && !name.isBlank() ? AccessDecision.allow(name) : AccessDecision.deny();
    }
}
