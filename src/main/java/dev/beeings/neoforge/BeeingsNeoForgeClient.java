package dev.beeings.neoforge;

//? if neoforge {
/*import dev.beeings.BeeingsClient;
import dev.beeings.network.BeePayloads;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.network.event.RegisterClientPayloadHandlersEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;

/^* NeoForge client entrypoint: forwards NeoForge client events to {@link BeeingsClient}. ^/
@Mod(value = "beeings", dist = Dist.CLIENT)
public final class BeeingsNeoForgeClient {
    public BeeingsNeoForgeClient(IEventBus modBus) {
        modBus.addListener((FMLClientSetupEvent event) -> BeeingsClient.init(() -> {
            var connection = Minecraft.getInstance().getConnection();
            return connection != null && connection.hasChannel(BeePayloads.Hello.ID);
        }));
        modBus.addListener((RegisterClientPayloadHandlersEvent event) -> event.register(BeePayloads.Bubble.ID,
                (payload, context) -> BeeingsClient.bubbleReceived(Minecraft.getInstance(), payload)));
        NeoForge.EVENT_BUS.addListener((ClientTickEvent.Post event) -> BeeingsClient.tick(Minecraft.getInstance()));
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut event) -> BeeingsClient.disconnected());
        NeoForge.EVENT_BUS.addListener((GameShuttingDownEvent event) -> BeeingsClient.stopping());
    }
}
*///?}
