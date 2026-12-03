package net.sculknet.sculklink.mixin;

import com.mojang.authlib.GameProfile;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.server.players.PlayerList;
import net.sculknet.sculklink.SculkLink;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.net.SocketAddress;
import java.util.UUID;

@Mixin(PlayerList.class)
public abstract class PlayerListMixin {
    @Inject(method = "canPlayerLogin", at = @At("HEAD"), cancellable = true)
    private void sculklink$enforceFriendsOnlyLogin(SocketAddress address, GameProfile profile, CallbackInfoReturnable<Component> cir) {
        if (SculkLink.getHostSession() == null || !SculkLink.getHostSession().isHosting()) {
            return;
        }
        UUID connectingId = profile.getId();
        Minecraft mc = Minecraft.getInstance();
        UUID hostId = mc != null && mc.getUser() != null ? mc.getUser().getProfileId() : null;
        if (connectingId != null && connectingId.equals(hostId)) {
            return;
        }
        if (!SculkLink.getFriendsManager().isFriend(connectingId)) {
            SculkLink.LOGGER.warn("Rejected non-friend login attempt from {} ({})", profile.getName(), connectingId);
            cir.setReturnValue(Component.literal("You must be on the host's Mojang Friends List to join this world."));
        }
    }
}
