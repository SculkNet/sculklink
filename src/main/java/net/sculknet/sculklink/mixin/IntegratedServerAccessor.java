package net.sculknet.sculklink.mixin;

import net.minecraft.client.server.IntegratedServer;
import net.minecraft.client.server.LanServerPinger;
import net.minecraft.world.level.GameType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Minecraft has no call that unpublishes a world. */
@Mixin(IntegratedServer.class)
public interface IntegratedServerAccessor {
    @Accessor("publishedPort")
    void sculklink$setPublishedPort(int port);

    @Accessor("publishedGameType")
    void sculklink$setPublishedGameType(GameType gameType);

    @Accessor("lanPinger")
    LanServerPinger sculklink$getLanPinger();

    @Accessor("lanPinger")
    void sculklink$setLanPinger(LanServerPinger pinger);
}
