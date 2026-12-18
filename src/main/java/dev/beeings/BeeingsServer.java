package dev.beeings;

import dev.beeings.brain.BeeBrain;
import dev.beeings.mind.BeeEvent.Kind;
import dev.beeings.network.BeePayloads;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.bee.Bee;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server-side hooks. Loader entrypoints (Fabric, NeoForge, Forge) forward their events here; nothing in this class
 * depends on a loader.
 */
public final class BeeingsServer {
    static final Logger LOGGER = LoggerFactory.getLogger("Beeings");
    private static final Map<MinecraftServer, BeeReactions> SERVERS = new ConcurrentHashMap<>();

    private BeeingsServer() {
    }

    /** Returns whether Beeings is enabled on this server; a disabled server should not advertise the hello channel,
     *  so clients keep their local fallback. */
    public static boolean serverStarting(MinecraftServer server) {
        BeeingsConfig config = BeeingsConfig.load();
        SERVERS.put(server, new BeeReactions(server, config));
        return config.enabled;
    }

    public static void serverStopping(MinecraftServer server) {
        BeeReactions reactions = SERVERS.remove(server);
        if (reactions != null) reactions.close();
    }

    public static void levelTickEnd(ServerLevel world) {
        BeeReactions reactions = SERVERS.get(world.getServer());
        if (reactions != null) reactions.tick(world);
    }

    /** Call after damage was actually dealt (amount above zero, not blocked), and on death. */
    public static void hurt(LivingEntity entity, DamageSource source) {
        if (entity instanceof Bee && entity.level() instanceof ServerLevel world) {
            BeeReactions reactions = SERVERS.get(world.getServer());
            if (reactions != null) {
                LivingEntity actor = source.getEntity() instanceof LivingEntity living ? living : null;
                reactions.nearby(world, entity.position(), Kind.HURT, actor, null);
            }
        }
    }

    public static void blockBroken(Level level, Player player, BlockPos pos, BlockState state) {
        if (level instanceof ServerLevel serverWorld) {
            if (state.is(BlockTags.BEEHIVES)) {
                blockEvent(serverWorld, pos, state, player, Kind.HIVE_BROKEN);
            } else if (state.is(BlockTags.FLOWERS)) {
                blockEvent(serverWorld, pos, state, player, Kind.FLOWER_BROKEN);
            }
        }
    }

    /** Replace the brain for future requests. Call from the server thread. */
    public static void setBrain(MinecraftServer server, BeeBrain brain) {
        Objects.requireNonNull(SERVERS.get(server), "Beeings server is not running").brain = Objects.requireNonNull(brain);
    }

    public static void placed(ServerLevel world, BlockPos pos, BlockState state, Player player) {
        if (state.is(BlockTags.FLOWERS)) {
            blockEvent(world, pos, state, player, Kind.FLOWER_PLACED);
        } else if (state.is(BlockTags.BEEHIVES)) {
            blockEvent(world, pos, state, player, Kind.HIVE_PLACED);
        }
    }

    public static void harvested(ServerLevel world, BlockPos pos, BlockState state, Player player, boolean smoked) {
        blockEvent(world, pos, state, player, smoked ? Kind.HONEY_TAKEN_SMOKED : Kind.HONEY_TAKEN);
    }

    private static void blockEvent(ServerLevel world, BlockPos pos, BlockState state, Player player, Kind kind) {
        BeeReactions reactions = SERVERS.get(world.getServer());
        if (reactions != null) {
            reactions.nearby(world, Vec3.atCenterOf(pos), kind, player, state.getBlock());
        }
    }

}
