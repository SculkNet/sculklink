package net.sculknet.sculklink.mixin;

import com.mojang.authlib.GameProfile;
import net.minecraft.network.chat.Component;
import net.minecraft.server.players.PlayerList;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.transport.P2pHostSession;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.net.SocketAddress;
import java.util.UUID;

@Mixin(PlayerList.class)
public abstract class PlayerListMixin {
    @Inject(method = "canPlayerLogin", at = @At("HEAD"), cancellable = true)
    private void sculklink$enforceAccessPolicy(SocketAddress address, GameProfile profile, CallbackInfoReturnable<Component> cir) {
        P2pHostSession session = SculkLink.getHostSession();
        if (session == null) {
            return;
        }
        UUID connectingId = profile.getId();
        if (session.allowsLogin(address, connectingId)) {
            return;
        }
        SculkLink.LOGGER.warn("Rejected login from {} ({}): not allowed while SculkLink protects this world", profile.getName(), connectingId);
        String reason;
        if (session.refusesDirectConnections(address)) {
            reason = "This world accepts only SculkLink connections.";
        } else if (session.activePolicy() == SculkLink.getFriendsAccessPolicy()) {
            reason = "The host could not confirm that you are on their Mojang Friends List.";
        } else {
            reason = "You do not have access to this world.";
        }
        cir.setReturnValue(Component.literal(reason));
    }
}
