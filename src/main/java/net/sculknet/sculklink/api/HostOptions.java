package net.sculknet.sculklink.api;

import java.util.Objects;
import java.util.Optional;

/** Options for {@link SculkLinkApi#startHosting}. They apply only to a world not yet published. */
public final class HostOptions {
    private static final HostOptions DEFAULTS = new HostOptions(null, false, 0);

    private final HostGameMode gameMode;
    private final boolean allowCommands;
    private final int port;

    private HostOptions(HostGameMode gameMode, boolean allowCommands, int port) {
        this.gameMode = gameMode;
        this.allowCommands = allowCommands;
        this.port = port;
    }

    /** The world's default game mode, no commands, and any free port. */
    public static HostOptions defaults() {
        return DEFAULTS;
    }

    /** Returns a copy with this game mode. {@code null} keeps the world's default. */
    public HostOptions withGameMode(HostGameMode gameMode) {
        return new HostOptions(gameMode, allowCommands, port);
    }

    public HostOptions withAllowCommands(boolean allowCommands) {
        return new HostOptions(gameMode, allowCommands, port);
    }

    /** Returns a copy with this local port: 0 for any free port, or 1024 to 65535. */
    public HostOptions withPort(int port) {
        if (port != 0 && (port < 1024 || port > 65535)) {
            throw new IllegalArgumentException("port must be 0 or between 1024 and 65535");
        }
        return new HostOptions(gameMode, allowCommands, port);
    }

    public Optional<HostGameMode> gameMode() {
        return Optional.ofNullable(gameMode);
    }

    public boolean allowCommands() {
        return allowCommands;
    }

    /** Returns the requested port, or 0 for any free port. */
    public int port() {
        return port;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof HostOptions that)) return false;
        return allowCommands == that.allowCommands && port == that.port && gameMode == that.gameMode;
    }

    @Override
    public int hashCode() {
        return Objects.hash(gameMode, allowCommands, port);
    }

    @Override
    public String toString() {
        return "HostOptions[gameMode=" + gameMode + ", allowCommands=" + allowCommands + ", port=" + port + "]";
    }
}
