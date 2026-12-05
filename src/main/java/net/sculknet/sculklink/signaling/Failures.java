package net.sculknet.sculklink.signaling;

import net.sculknet.sculklink.api.SculkLinkException;

import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

public final class Failures {
    private Failures() {
    }

    public static SculkLinkException toApiError(Throwable error, SculkLinkException.Reason reason, String message) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof SculkLinkException known) {
            return new SculkLinkException(known.reason(), known.getMessage(), known);
        }
        return new SculkLinkException(reason, message, cause);
    }
}
