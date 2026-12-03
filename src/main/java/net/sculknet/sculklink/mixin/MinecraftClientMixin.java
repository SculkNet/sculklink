package net.sculknet.sculklink.mixin;

import net.minecraft.client.Minecraft;
import net.sculknet.sculklink.SculkLink;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public abstract class MinecraftClientMixin {
    @Inject(method = "tick", at = @At("TAIL"))
    private void sculklink$onClientTick(CallbackInfo ci) {
        SculkLink.onClientTick((Minecraft) (Object) this);
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void sculklink$onClientClose(CallbackInfo ci) {
        SculkLink.shutdown();
    }
}
