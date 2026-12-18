package dev.beeings.neoforge;

//? if neoforge {
/*import dev.beeings.BeeingsServer;
import dev.beeings.network.BeePayloads;
import dev.beeings.platform.BeeingsPlatform;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

import java.nio.file.Path;

/^* NeoForge entrypoint: installs the platform and forwards NeoForge events to {@link BeeingsServer}. ^/
@Mod("beeings")
public final class BeeingsNeoForge implements BeeingsPlatform {
    public BeeingsNeoForge(IEventBus modBus) {
        BeeingsPlatform.install(this);
        modBus.addListener(BeeingsNeoForge::registerPayloads);
        NeoForge.EVENT_BUS.addListener((ServerStartingEvent event) -> BeeingsServer.serverStarting(event.getServer()));
        NeoForge.EVENT_BUS.addListener((ServerStoppingEvent event) -> BeeingsServer.serverStopping(event.getServer()));
        NeoForge.EVENT_BUS.addListener((LevelTickEvent.Post event) -> {
            if (event.getLevel() instanceof ServerLevel level) BeeingsServer.levelTickEnd(level);
        });
        NeoForge.EVENT_BUS.addListener((LivingDamageEvent.Post event) -> {
            if (event.getNewDamage() > 0) BeeingsServer.hurt(event.getEntity(), event.getSource());
        });
        NeoForge.EVENT_BUS.addListener((LivingDeathEvent event) -> BeeingsServer.hurt(event.getEntity(), event.getSource()));
        // Lowest priority and skipped when cancelled, so this only sees breaks that will happen (Fabric: AFTER).
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, false, (BlockEvent.BreakEvent event) ->
                BeeingsServer.blockBroken((net.minecraft.world.level.Level) event.getLevel(), event.getPlayer(),
                        event.getPos(), event.getState()));
    }

    private static void registerPayloads(RegisterPayloadHandlersEvent event) {
        // Optional channels: vanilla clients can join, and this client can join vanilla servers.
        var registrar = event.registrar("1").optional();
        //? if >=1.21.8 {
        registrar.playToClient(BeePayloads.Bubble.ID, BeePayloads.Bubble.CODEC);
        registrar.playToClient(BeePayloads.Hello.ID, BeePayloads.HELLO_CODEC);
        //?} else {
        /^// No client-only handler event yet; the lambda only touches client classes once a bubble arrives.
        registrar.playToClient(BeePayloads.Bubble.ID, BeePayloads.Bubble.CODEC,
                (payload, context) -> dev.beeings.BeeingsClient.bubbleReceived(payload));
        registrar.playToClient(BeePayloads.Hello.ID, BeePayloads.HELLO_CODEC,
                (payload, context) -> dev.beeings.BeeingsClient.helloReceived());
        ^///?}
    }

    @Override
    public Path configDir() {
        return FMLPaths.CONFIGDIR.get();
    }

    @Override
    public boolean canSend(ServerPlayer player, net.minecraft.network.protocol.common.custom.CustomPacketPayload.Type<?> type) {
        return player.connection.hasChannel(type);
    }

    @Override
    public void send(ServerPlayer player, net.minecraft.network.protocol.common.custom.CustomPacketPayload payload) {
        PacketDistributor.sendToPlayer(player, payload);
    }
}
*///?}
