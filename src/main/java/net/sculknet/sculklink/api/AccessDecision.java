package net.sculknet.sculklink.api;

import java.util.Objects;
import java.util.Optional;

/** The result of an {@link AccessPolicy} check. */
public final class AccessDecision {
    private static final AccessDecision DENY = new AccessDecision(null);

    private final String accountName;

    private AccessDecision(String accountName) {
        this.accountName = accountName;
    }

    /**
     * Allows the player. The name must be the current Mojang account name: SculkLink uses it to verify
     * the session proof, so a wrong name fails the join.
     */
    public static AccessDecision allow(String accountName) {
        if (accountName == null || accountName.isBlank()) {
            throw new IllegalArgumentException("accountName must not be null or blank");
        }
        return new AccessDecision(accountName);
    }

    public static AccessDecision deny() {
        return DENY;
    }

    public boolean isAllowed() {
        return accountName != null;
    }

    public Optional<String> accountName() {
        return Optional.ofNullable(accountName);
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof AccessDecision that && Objects.equals(accountName, that.accountName);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(accountName);
    }

    @Override
    public String toString() {
        return accountName == null ? "AccessDecision[denied]" : "AccessDecision[allowed, name=" + accountName + "]";
    }
}
