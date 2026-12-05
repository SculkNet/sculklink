package net.sculknet.sculklink.mixin;

import net.minecraft.client.server.IntegratedServer;
import net.minecraft.client.server.LanServerPinger;
import net.minecraft.world.level.GameType;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.transport.P2pHostSession;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(IntegratedServer.class)
public abstract class IntegratedServerMixin {
    // No LAN announcement for an online-only publication.
    @Redirect(method = "publishServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/server/LanServerPinger;start()V"))
    private void sculklink$startLanPinger(LanServerPinger pinger) {
        P2pHostSession session = SculkLink.getHostSession();
        if (session == null || !session.holdsLanAnnouncement((IntegratedServer) (Object) this)) {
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
}
