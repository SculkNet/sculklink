package net.sculknet.sculklink.api;

import java.util.Objects;

/** The error of API result stages. A minor version can add reasons, so handle unknown ones. */
public final class SculkLinkException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final Reason reason;

    public SculkLinkException(Reason reason, String message) {
        super(message);
        this.reason = Objects.requireNonNull(reason, "reason");
    }

    public SculkLinkException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = Objects.requireNonNull(reason, "reason");
    }

    public Reason reason() {
        return reason;
    }

    public enum Reason {
        /** Includes an account with no Mojang profile key. */
        NOT_SIGNED_IN,
        NO_WORLD,
        ALREADY_HOSTING,
        PUBLISH_FAILED,
        SIGNALING_UNAVAILABLE,
        STOPPED,
        /** Includes a join that the host denies. */
        TIMEOUT,
        /** Current hosts do not send a rejection. */
        REJECTED,
        /** The relay rejected the account, or the host identity check failed. */
        AUTH_FAILED,
        CONNECTION_FAILED,
        CANCELLED,
        SUPERSEDED,
        SHUTDOWN,
        INTERNAL
    }
}
