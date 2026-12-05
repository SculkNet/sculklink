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

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The login restriction outlasts the listener, so a connection still in login cannot get in.
 * The monitor serializes world publications with ownership changes.
 */
final class OnlineListener {
    private volatile IntegratedServer restricted;
    // publishServer binds and starts the LAN pinger on its caller's thread.
    private final ThreadLocal<IntegratedServer> opening = new ThreadLocal<>();
    private List<ChannelFuture> channels = List.of();

    /** Client thread only. A world that someone else published stays theirs. */
    synchronized boolean open(IntegratedServer server, GameType gameType, boolean allowCommands, int port) {
        if (server.isPublished()) {
            return true;
        }
        List<ChannelFuture> before = listening(server);
        // Set before publishing, so no login gets in first.
        restricted = server;
        opening.set(server);
        boolean published;
        try {
            published = server.publishServer(gameType, allowCommands, port);
        } finally {
            opening.remove();
        }
        List<ChannelFuture> added = listening(server);
        added.removeAll(before);
        channels = added;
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
        return opening.get() == server;
    }

    void onPublished(IntegratedServer server) {
        if (!isOpening(server)) {
            handOver(server);
        }
    }

    /** Client thread only. On failure, closes the added listeners and keeps the restriction. */
    synchronized boolean keepForLan(IntegratedServer server) {
        // A closed listener needs a new publication, which hands the world over.
        if (restricted != server || !server.isPublished()) {
            return true;
        }
        List<ChannelFuture> before = listening(server);
        boolean reachable = listenOnLan(server);
        List<ChannelFuture> added = listening(server);
        added.removeAll(before);
        if (reachable) {
            handOver(server);
        } else {
            closeChannels(server, added);
        }
        return reachable;
    }

    // A wildcard listener cannot share the port with the loopback one, and Windows cannot rebind a
    // port that still has connections. So add one listener per address and keep the loopback one.
    private static boolean listenOnLan(IntegratedServer server) {
        List<InetAddress> addresses = new ArrayList<>();
        try {
            for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (network.isUp() && !network.isLoopback()) {
                    addresses.addAll(Collections.list(network.getInetAddresses()));
                }
            }
        } catch (SocketException e) {
            SculkLink.LOGGER.warn("Could not list the network addresses: {}", e.getMessage());
            return false;
        }
        // The LAN announcement uses IPv4, so an IPv6 listener alone does not count.
        boolean reachable = false;
        for (InetAddress address : addresses) {
            // The LAN announcement uses IPv4, so link-local IPv6 has no use here.
            if (address instanceof Inet6Address && address.isLinkLocalAddress()) {
                continue;
            }
            try {
                server.getConnection().startTcpServerListener(address, server.getPort());
                reachable |= address instanceof Inet4Address;
            } catch (Exception e) {
                SculkLink.LOGGER.warn("Could not listen on a network address: {}", e.getMessage());
            }
        }
        return reachable;
    }

    private synchronized void handOver(IntegratedServer server) {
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

    synchronized void close(IntegratedServer server) {
        if (restricted != server || channels.isEmpty()) {
            return;
        }
        closeChannels(server, channels);
        channels = List.of();
        ServerConnectionListener listener = server.getConnection();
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

    private static void closeChannels(IntegratedServer server, List<ChannelFuture> closing) {
        List<ChannelFuture> all = ((ServerConnectionListenerAccessor) server.getConnection()).sculklink$getChannels();
        synchronized (all) {
            all.removeAll(closing);
        }
        closing.forEach(future -> future.channel().close().awaitUninterruptibly());
    }
}
