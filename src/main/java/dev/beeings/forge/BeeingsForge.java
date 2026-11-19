package dev.beeings.forge;

//? if forge {
/*import dev.beeings.BeeingsServer;
import dev.beeings.network.BeePayloads;
import dev.beeings.platform.BeeingsPlatform;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.living.LivingDamageEvent;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.event.server.ServerStartingEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.network.Channel;
import net.minecraftforge.network.ChannelBuilder;

import java.nio.file.Path;

/^* Forge entrypoint: installs the platform and forwards Forge events to {@link BeeingsServer}. ^/
@Mod("beeings")
public final class BeeingsForge implements BeeingsPlatform {
    private static Channel<CustomPacketPayload> bubbles;
    private static Channel<CustomPacketPayload> hello;

    public BeeingsForge(FMLJavaModLoadingContext context) {
        BeeingsPlatform.install(this);
        // Optional channels: vanilla clients can join, and this client can join vanilla servers.
        // The handler only touches client classes once a bubble actually arrives (never on a dedicated server).
        bubbles = ChannelBuilder.named(BeePayloads.Bubble.ID.id()).optional().payloadChannel()
                .play().clientbound()
                .addMain(BeePayloads.Bubble.ID, BeePayloads.Bubble.CODEC,
                        (payload, ctx) -> dev.beeings.BeeingsClient.bubbleReceived(payload))
                .build();
        hello = ChannelBuilder.named(BeePayloads.Hello.ID.id()).optional().payloadChannel()
                .play().clientbound()
                .addMain(BeePayloads.Hello.ID, BeePayloads.HELLO_CODEC,
                        (payload, ctx) -> dev.beeings.BeeingsClient.helloReceived())
                .build();

        //? if >=1.21.8 {
        ServerStartingEvent.BUS.addListener(event -> {
            BeeingsServer.serverStarting(event.getServer());
        });
        ServerStoppingEvent.BUS.addListener(event -> {
            BeeingsServer.serverStopping(event.getServer());
        });
        TickEvent.LevelTickEvent.Post.BUS.addListener(event -> {
            //? if >=1.21.11 {
            if (event.level() instanceof ServerLevel level) BeeingsServer.levelTickEnd(level);
            //?} else
            //if (event.level instanceof ServerLevel level) BeeingsServer.levelTickEnd(level);
        });
        // Forge posts this just before health is lowered, with armour and absorption already applied.
        LivingDamageEvent.BUS.addListener(event -> {
            if (event.getAmount() > 0) BeeingsServer.hurt(event.getEntity(), event.getSource());
        });
        LivingDeathEvent.BUS.addListener(event -> {
            BeeingsServer.hurt(event.getEntity(), event.getSource());
        });
        BlockEvent.BreakEvent.BUS.addListener(event -> {
            BeeingsServer.blockBroken((net.minecraft.world.level.Level) event.getLevel(), event.getPlayer(),
                    event.getPos(), event.getState());
        });
        //?} else {
        /^// EventBus 6: one game bus for everything.
        var bus = net.minecraftforge.common.MinecraftForge.EVENT_BUS;
        bus.addListener((ServerStartingEvent event) -> BeeingsServer.serverStarting(event.getServer()));
        bus.addListener((ServerStoppingEvent event) -> BeeingsServer.serverStopping(event.getServer()));
        bus.addListener((TickEvent.LevelTickEvent.Post event) -> {
            if (event.level instanceof ServerLevel level) BeeingsServer.levelTickEnd(level);
        });
        bus.addListener((LivingDamageEvent event) -> {
            if (event.getAmount() > 0) BeeingsServer.hurt(event.getEntity(), event.getSource());
        });
        bus.addListener((LivingDeathEvent event) -> BeeingsServer.hurt(event.getEntity(), event.getSource()));
        bus.addListener((BlockEvent.BreakEvent event) -> BeeingsServer.blockBroken(
                (net.minecraft.world.level.Level) event.getLevel(), event.getPlayer(), event.getPos(), event.getState()));
        ^///?}
    }

    @Override
    public Path configDir() {
        return FMLPaths.CONFIGDIR.get();
    }

    @Override
    public boolean canSend(ServerPlayer player, CustomPacketPayload.Type<?> type) {
        return channel(type).isRemotePresent(player.connection.getConnection());
    }

    @Override
    public void send(ServerPlayer player, CustomPacketPayload payload) {
        channel(payload.type()).send(payload, player.connection.getConnection());
    }

    private static Channel<CustomPacketPayload> channel(CustomPacketPayload.Type<?> type) {
        return type == BeePayloads.Bubble.ID ? bubbles : hello;
    }
}
*///?}
