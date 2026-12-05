package net.sculknet.sculklink.transport;

import io.netty.channel.ChannelFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.client.server.LanServerPinger;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.server.network.ServerConnectionListener;
import net.minecraft.world.level.GameType;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.mixin.IntegratedServerAccessor;
import net.sculknet.sculklink.mixin.ServerConnectionListenerAccessor;

import java.util.ArrayList;
import java.util.List;

/** The login restriction outlasts the listener, so a connection still in login cannot get in. */
final class OnlineListener {
    private volatile IntegratedServer restricted;
    private volatile boolean opening;
    // Guarded by this object.
    private List<ChannelFuture> channels = List.of();

    /** Client thread only. */
    boolean open(IntegratedServer server, GameType gameType, boolean allowCommands, int port) {
        List<ChannelFuture> before = listening(server);
        // Set before publishing, so no login gets in first.
        restricted = server;
        opening = true;
        boolean published;
        try {
            published = server.publishServer(gameType, allowCommands, port);
        } finally {
            opening = false;
        }
        List<ChannelFuture> added = listening(server);
        added.removeAll(before);
        synchronized (this) {
            channels = added;
        }
        if (!published) {
            // The port can be open even when Minecraft reports a failure.
            close(server);
        }
        return published;
    }

    private static List<ChannelFuture> listening(IntegratedServer server) {
        List<ChannelFuture> all = ((ServerConnectionListenerAccessor) server.getConnection()).sculklink$getChannels();
        synchronized (all) {
            return new ArrayList<>(all);
        }
    }

    boolean isOpening(IntegratedServer server) {
        return opening && restricted == server;
    }

    void onPublished(IntegratedServer server) {
        if (!opening) {
            keepForLan(server);
        }
    }

    /** Client thread only. Also starts the LAN announcement that was held back. */
    synchronized void keepForLan(IntegratedServer server) {
        if (restricted == server) {
            restricted = null;
            channels = List.of();
            LanServerPinger pinger = ((IntegratedServerAccessor) server).sculklink$getLanPinger();
            if (pinger != null && pinger.getState() == Thread.State.NEW) {
                pinger.start();
            }
        }
    }

    boolean isOnlineOnly(IntegratedServer server) {
        return server != null && restricted == server;
    }

    boolean restrictsLogins() {
        IntegratedServer server = restricted;
        return server != null && server.isRunning();
    }

    synchronized void forgetUnless(IntegratedServer current) {
        if (restricted != null && restricted != current && !restricted.isRunning()) {
            restricted = null;
            channels = List.of();
        }
    }

    void close(IntegratedServer server) {
        List<ChannelFuture> owned;
        synchronized (this) {
            if (restricted != server || channels.isEmpty()) {
                return;
            }
            owned = channels;
            channels = List.of();
        }
        ServerConnectionListener listener = server.getConnection();
        List<ChannelFuture> all = ((ServerConnectionListenerAccessor) listener).sculklink$getChannels();
        synchronized (all) {
            all.removeAll(owned);
        }
        owned.forEach(future -> future.channel().close().awaitUninterruptibly());
        for (Connection connection : List.copyOf(listener.getConnections())) {
            if (!connection.isMemoryConnection()) {
                connection.disconnect(Component.literal("The host closed this world to multiplayer."));
            }
        }

        IntegratedServerAccessor state = (IntegratedServerAccessor) server;
        LanServerPinger pinger = state.sculklink$getLanPinger();
        if (pinger != null) {
            pinger.interrupt();
            state.sculklink$setLanPinger(null);
        }
        state.sculklink$setPublishedPort(-1);
        state.sculklink$setPublishedGameType(null);
        // Undo the command setting that publishing applied.
        server.getPlayerList().setAllowCommandsForAllPlayers(false);
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        if (player != null) {
            player.setPermissionLevel(server.getProfilePermissions(player.getGameProfile()));
        }
        server.execute(() -> server.getPlayerList().getPlayers().forEach(server.getCommands()::sendCommands));
        mc.updateTitle();
        SculkLink.LOGGER.info("Closed the world listener that online hosting opened");
    }
}
