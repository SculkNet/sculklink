package net.sculknet.sculklink.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.client.server.LanServerPinger;
import net.minecraft.world.level.GameType;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.transport.P2pHostSession;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.net.InetAddress;
import java.net.UnknownHostException;

@Mixin(IntegratedServer.class)
public abstract class IntegratedServerMixin {
    // Serialized so online hosting can tell its own listener from other ones.
    @WrapMethod(method = "publishServer")
    private boolean sculklink$serializePublish(GameType gameType, boolean allowCommands, int port, Operation<Boolean> original) {
        P2pHostSession session = SculkLink.getHostSession();
        if (session == null) {
            return original.call(gameType, allowCommands, port);
        }
        synchronized (session.publicationLock()) {
            return original.call(gameType, allowCommands, port);
        }
    }

    // An online-only publication listens on IPv4 loopback, which the bridges use.
    @ModifyArg(method = "publishServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/network/ServerConnectionListener;startTcpServerListener(Ljava/net/InetAddress;I)V"), index = 0)
    private InetAddress sculklink$bindAddress(InetAddress address) throws UnknownHostException {
        return sculklink$isOnlineOnly() ? InetAddress.getByAddress(new byte[] {127, 0, 0, 1}) : address;
    }

    // No LAN announcement for an online-only publication.
    @Redirect(method = "publishServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/server/LanServerPinger;start()V"))
    private void sculklink$startLanPinger(LanServerPinger pinger) {
        if (!sculklink$isOnlineOnly()) {
            pinger.start();
        }
    }

    @Inject(method = "publishServer", at = @At("RETURN"))
    private void sculklink$onPublish(GameType gameType, boolean allowCommands, int port, CallbackInfoReturnable<Boolean> cir) {
        P2pHostSession session = SculkLink.getHostSession();
        if (session != null && cir.getReturnValue()) {
            session.onWorldPublished((IntegratedServer) (Object) this);
        }
    }

    @Unique
    private boolean sculklink$isOnlineOnly() {
        P2pHostSession session = SculkLink.getHostSession();
        return session != null && session.isPublishingForOnlineOnly((IntegratedServer) (Object) this);
    }
}
