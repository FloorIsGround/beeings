package dev.beeings.forge;

//? if forge {
/*import dev.beeings.BeeingsClient;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;

/^* Forge client setup. Ticks come from a vanilla mixin, so only setup needs a Forge event. Only loaded on the client. ^/
final class BeeingsForgeClient {
    private BeeingsForgeClient() {
    }

    //? if >=1.21.8 {
    @Mod.EventBusSubscriber(modid = "beeings", value = Dist.CLIENT)
    static final class Events {
        @net.minecraftforge.eventbus.api.listener.SubscribeEvent
        static void setup(FMLClientSetupEvent event) {
            event.enqueueWork(BeeingsClient::init);
        }
    }
    //?} else {
    /^// EventBus 6: lifecycle events live on the mod bus.
    @Mod.EventBusSubscriber(modid = "beeings", value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
    static final class ModEvents {
        @net.minecraftforge.eventbus.api.SubscribeEvent
        static void setup(FMLClientSetupEvent event) {
            event.enqueueWork(BeeingsClient::init);
        }
    }
    ^///?}
}
*///?}
