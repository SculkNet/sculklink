package net.sculknet.sculklink.loaders.fabric;

//? if fabric {
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.sculknet.sculklink.SculkLink;

public final class FabricEntrypoint implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        KeyBindingHelper.registerKeyBinding(SculkLink.OPEN_FRIENDS_KEY);
        SculkLink.initialize(FabricLoader.getInstance().getConfigDir());
    }
}
//?}
