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
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;

import java.nio.file.Path;

/** Fabric entrypoint: installs the platform and forwards Fabric API events to {@link BeeingsServer}. */
public final class BeeingsFabric implements ModInitializer, BeeingsPlatform {
    @Override
    public void onInitialize() {
        BeeingsPlatform.install(this);
        PayloadTypeRegistry.playS2C().register(BeePayloads.Bubble.ID, BeePayloads.Bubble.CODEC);
        PayloadTypeRegistry.playS2C().register(BeePayloads.Hello.ID, BeePayloads.HELLO_CODEC);
        ServerLifecycleEvents.SERVER_STARTING.register(BeeingsServer::serverStarting);
        ServerLifecycleEvents.SERVER_STOPPING.register(BeeingsServer::serverStopping);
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
    public boolean canSend(ServerPlayer player, CustomPacketPayload.Type<?> type) {
        return ServerPlayNetworking.canSend(player, type);
    }

    @Override
    public void send(ServerPlayer player, CustomPacketPayload payload) {
        ServerPlayNetworking.send(player, payload);
    }
}
//?}
