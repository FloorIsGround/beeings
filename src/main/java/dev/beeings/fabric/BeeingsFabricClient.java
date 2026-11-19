package dev.beeings.fabric;

//? if fabric {
import dev.beeings.BeeingsClient;
import dev.beeings.network.BeePayloads;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;

/** Fabric client entrypoint: forwards Fabric API client events to {@link BeeingsClient}. */
public final class BeeingsFabricClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        BeeingsClient.init();
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> BeeingsClient.stopping());
        ClientPlayNetworking.registerGlobalReceiver(BeePayloads.Hello.ID,
                (payload, context) -> BeeingsClient.helloReceived());
        ClientPlayNetworking.registerGlobalReceiver(BeePayloads.Bubble.ID,
                (payload, context) -> BeeingsClient.bubbleReceived(context.client(), payload));
    }
}
//?}
