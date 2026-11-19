package dev.beeings.forge;

//? if forge {
/*import dev.beeings.BeeingsClient;
import net.minecraft.client.Minecraft;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;

/^* Forge client hooks: forwards Forge client events to {@link BeeingsClient}. Only loaded on the client. ^/
final class BeeingsForgeClient {
    private BeeingsForgeClient() {
    }

    static void setup() {
        BeeingsClient.init(() -> {
            var listener = Minecraft.getInstance().getConnection();
            return listener != null && BeeingsForge.hello.isRemotePresent(listener.getConnection());
        });
    }

    //? if >=1.21.8 {
    @Mod.EventBusSubscriber(modid = "beeings", value = Dist.CLIENT)
    static final class Events {
        @net.minecraftforge.eventbus.api.listener.SubscribeEvent
        static void setup(FMLClientSetupEvent event) {
            event.enqueueWork(BeeingsForgeClient::setup);
        }

        @net.minecraftforge.eventbus.api.listener.SubscribeEvent
        static void endClientTick(TickEvent.ClientTickEvent.Post event) {
            BeeingsClient.tick(Minecraft.getInstance());
        }

        @net.minecraftforge.eventbus.api.listener.SubscribeEvent
        static void loggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
            BeeingsClient.disconnected();
        }
    }
    //?} else {
    /^// EventBus 6: mod-lifecycle events and game events live on separate buses.
    @Mod.EventBusSubscriber(modid = "beeings", value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
    static final class ModEvents {
        @net.minecraftforge.eventbus.api.SubscribeEvent
        static void setup(FMLClientSetupEvent event) {
            event.enqueueWork(BeeingsForgeClient::setup);
        }
    }

    @Mod.EventBusSubscriber(modid = "beeings", value = Dist.CLIENT)
    static final class GameEvents {
        @net.minecraftforge.eventbus.api.SubscribeEvent
        static void endClientTick(TickEvent.ClientTickEvent.Post event) {
            BeeingsClient.tick(Minecraft.getInstance());
        }

        @net.minecraftforge.eventbus.api.SubscribeEvent
        static void loggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
            BeeingsClient.disconnected();
        }
    }
    ^///?}
}
*///?}
