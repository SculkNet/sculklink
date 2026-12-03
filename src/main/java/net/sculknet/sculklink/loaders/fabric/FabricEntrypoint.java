package net.sculknet.sculklink.loaders.fabric;

//? if fabric {
import net.fabricmc.api.ClientModInitializer;
import net.sculknet.sculklink.SculkLink;

public final class FabricEntrypoint implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        SculkLink.initialize();
    }
}
//?}
