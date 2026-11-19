package dev.beeings.fabric;

//? if fabric {
import dev.beeings.BeeingsServer;
import dev.beeings.network.BeePayloads;
import dev.beeings.platform.BeeingsPlatform;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.level.ServerPlayer;

import java.nio.file.Path;

/** Fabric entrypoint: installs the platform and forwards Fabric API events to {@link BeeingsServer}. */
public final class BeeingsFabric implements ModInitializer, BeeingsPlatform {
    @Override
    public void onInitialize() {
        BeeingsPlatform.install(this);
        PayloadTypeRegistry.playS2C().register(BeePayloads.Bubble.ID, BeePayloads.Bubble.CODEC);
        PayloadTypeRegistry.playC2S().register(BeePayloads.Hello.ID, BeePayloads.HELLO_CODEC);
        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            // Advertising beeings:hello makes clients hand bubbles over to this server, so only advertise it
            // when this server will actually react; a disabled server leaves clients on their local fallback.
            if (BeeingsServer.serverStarting(server)) {
                ServerPlayNetworking.registerGlobalReceiver(BeePayloads.Hello.ID, (payload, context) -> { });
            }
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            ServerPlayNetworking.unregisterGlobalReceiver(BeePayloads.Hello.ID.id());
            BeeingsServer.serverStopping(server);
        });
        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, base, damage, blocked) -> {
            if (damage > 0 && !blocked) BeeingsServer.hurt(entity, source);
        });
        ServerLivingEntityEvents.AFTER_DEATH.register(BeeingsServer::hurt);
        ServerTickEvents.END_WORLD_TICK.register(BeeingsServer::levelTickEnd);
        PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, blockEntity) ->
                BeeingsServer.blockBroken(world, player, pos, state));
    }

    @Override
    public Path configDir() {
        return FabricLoader.getInstance().getConfigDir();
    }

    @Override
    public boolean canSendBubble(ServerPlayer player) {
        return ServerPlayNetworking.canSend(player, BeePayloads.Bubble.ID);
    }

    @Override
    public void sendBubble(ServerPlayer player, BeePayloads.Bubble bubble) {
        ServerPlayNetworking.send(player, bubble);
    }
}
//?}
