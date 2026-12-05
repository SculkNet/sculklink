package net.sculknet.sculklink.api;

import java.util.Map;
import java.util.UUID;

/**
 * Decides which Mojang profiles can use an online hosting session. SculkLink calls it often, from
 * network and server threads, so it must be thread-safe and must not block or wait for the client
 * thread. A {@code null} result or an exception means deny. The host's own profile is not checked.
 *
 * <p>A change takes effect at the next check. An action that already passed a check can complete.
 */
@FunctionalInterface
public interface AccessPolicy {
    /** Checks one player by Mojang profile UUID, which is never null. */
    AccessDecision check(UUID profileId);

    /** Allows exactly these profiles, mapped to their current Mojang names. Names must not be blank. */
    static AccessPolicy allowProfiles(Map<UUID, String> accountNamesById) {
        Map<UUID, String> copy = Map.copyOf(accountNamesById);
        for (String name : copy.values()) {
            if (name.isBlank()) {
                throw new IllegalArgumentException("account name must not be blank");
            }
        }
        return profileId -> {
            String name = profileId == null ? null : copy.get(profileId);
            return name == null ? AccessDecision.deny() : AccessDecision.allow(name);
        };
    }

    /** Denies every player. */
    static AccessPolicy denyAll() {
        return profileId -> AccessDecision.deny();
    }
}
