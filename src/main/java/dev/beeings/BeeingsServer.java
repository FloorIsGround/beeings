package dev.beeings;

import dev.beeings.brain.BeeBrain;
import dev.beeings.mind.BeeEvent.Kind;
import dev.beeings.network.BeePayloads;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.BlockState;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.entity.passive.BeeEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

public final class BeeingsServer implements ModInitializer {
    static final Logger LOGGER = LoggerFactory.getLogger("Beeings");
    private static final Map<MinecraftServer, BeeReactions> SERVERS = new ConcurrentHashMap<>();

    @Override
    public void onInitialize() {
        BeePayloads.register();
        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            BeeingsConfig config = BeeingsConfig.load();
            SERVERS.put(server, new BeeReactions(server, config));
            // Advertising beeings:hello makes clients hand bubbles over to this server, so only advertise it
            // when this server will actually react; a disabled server leaves clients on their local fallback.
            if (config.enabled) ServerPlayNetworking.registerGlobalReceiver(BeePayloads.Hello.ID, (payload, context) -> { });
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            ServerPlayNetworking.unregisterGlobalReceiver(BeePayloads.Hello.ID.id());
            BeeReactions reactions = SERVERS.remove(server);
            if (reactions != null) reactions.close();
        });
        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, base, damage, blocked) -> {
            if (damage > 0 && !blocked) hurt(entity, source);
        });
        ServerLivingEntityEvents.AFTER_DEATH.register(BeeingsServer::hurt);
        ServerTickEvents.END_WORLD_TICK.register(world -> {
            BeeReactions reactions = SERVERS.get(world.getServer());
            if (reactions != null) reactions.tick(world);
        });
        PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, blockEntity) -> {
            if (world instanceof ServerWorld serverWorld) {
                if (state.isIn(BlockTags.BEEHIVES)) {
                    blockEvent(serverWorld, pos, state, player, Kind.HIVE_BROKEN);
                } else if (state.isIn(BlockTags.FLOWERS)) {
                    blockEvent(serverWorld, pos, state, player, Kind.FLOWER_BROKEN);
                }
            }
        });
    }

    /** Replace the brain for future requests. Call from the server thread. */
    public static void setBrain(MinecraftServer server, BeeBrain brain) {
        Objects.requireNonNull(SERVERS.get(server), "Beeings server is not running").brain = Objects.requireNonNull(brain);
    }

    private static void hurt(LivingEntity entity, DamageSource source) {
        if (entity instanceof BeeEntity && entity.getEntityWorld() instanceof ServerWorld world) {
            BeeReactions reactions = SERVERS.get(world.getServer());
            if (reactions != null) {
                LivingEntity actor = source.getAttacker() instanceof LivingEntity living ? living : null;
                reactions.nearby(world, entity.getEntityPos(), Kind.HURT, actor, null);
            }
        }
    }

    public static void placed(ServerWorld world, BlockPos pos, BlockState state, PlayerEntity player) {
        if (state.isIn(BlockTags.FLOWERS)) {
            blockEvent(world, pos, state, player, Kind.FLOWER_PLACED);
        } else if (state.isIn(BlockTags.BEEHIVES)) {
            blockEvent(world, pos, state, player, Kind.HIVE_PLACED);
        }
    }

    public static void harvested(ServerWorld world, BlockPos pos, BlockState state, PlayerEntity player, boolean smoked) {
        blockEvent(world, pos, state, player, smoked ? Kind.HONEY_TAKEN_SMOKED : Kind.HONEY_TAKEN);
    }

    private static void blockEvent(ServerWorld world, BlockPos pos, BlockState state, PlayerEntity player, Kind kind) {
        BeeReactions reactions = SERVERS.get(world.getServer());
        if (reactions != null) {
            reactions.nearby(world, Vec3d.ofCenter(pos), kind, player, state.getBlock());
        }
    }

}
