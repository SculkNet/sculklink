package net.sculknet.sculklink.ui;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.yggdrasil.ProfileResult;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.client.resources.PlayerSkin;
import net.sculknet.sculklink.SculkLink;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

public final class FriendSkinCache {
    private static final Map<UUID, Supplier<PlayerSkin>> CACHE = new ConcurrentHashMap<>();

    private FriendSkinCache() {
    }

    public static PlayerSkin resolve(UUID uuid, String name) {
        Supplier<PlayerSkin> supplier = CACHE.get(uuid);
        if (supplier != null) {
            return supplier.get();
        }
        PlayerSkin fallback = DefaultPlayerSkin.get(uuid);
        CACHE.put(uuid, () -> fallback);

        Minecraft mc = Minecraft.getInstance();
        CompletableFuture.runAsync(() -> {
            try {
                ProfileResult fetched = mc.getMinecraftSessionService().fetchProfile(uuid, false);
                GameProfile profile = fetched != null ? fetched.profile() : new GameProfile(uuid, name);
                Supplier<PlayerSkin> loaded = mc.getSkinManager().lookupInsecure(profile);
                CACHE.put(uuid, loaded);
            } catch (RuntimeException e) {
                SculkLink.LOGGER.debug("Could not fetch skin profile for {}: {}", name, e.getMessage());
            }
        }, Util.backgroundExecutor());
        return fallback;
    }
}
