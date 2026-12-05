package net.sculknet.sculklink;

import net.sculknet.sculklink.api.SculkLinkApi;

import java.util.Objects;

public final class ApiAccess {
    private static volatile SculkLinkApi instance;

    private ApiAccess() {
    }

    public static SculkLinkApi get() {
        return instance;
    }

    public static synchronized void install(SculkLinkApi api) {
        Objects.requireNonNull(api, "api");
        if (instance != null) {
            throw new IllegalStateException("SculkLink API is already installed");
        }
        instance = api;
    }
}
