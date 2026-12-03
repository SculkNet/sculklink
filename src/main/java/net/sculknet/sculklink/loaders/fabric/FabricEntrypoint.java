package net.sculknet.sculklink.loaders.fabric;

//? if fabric {
import net.fabricmc.api.ModInitializer;
import net.sculknet.sculklink.SculkLink;

public final class FabricEntrypoint implements ModInitializer {
    @Override
    public void onInitialize() {
        SculkLink.initialize();
    }
}
//?}
