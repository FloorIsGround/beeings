package dev.beechat.loadtest;

import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BeehiveBlockEntity;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.registry.RegistryKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.WorldChunk;
import net.minecraft.world.rule.GameRules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Seed scouting for playtests: generates the chunks around spawn, lists every natural bee nest (position,
 * distance, biome, bees inside) and the biomes nearby, writes scout.txt in the run dir, sets morning, clear
 * weather and held daylight so the saved world is ready for a playtest, then stops the server.
 * Enabled with -Pscout=&lt;radiusChunks&gt; on runServerLoadTest; never part of the shipped mod.
 */
final class SeedScout {
    private static final Logger LOGGER = LoggerFactory.getLogger("BeeChatSeedScout");

    private SeedScout() {
    }

    static void run(MinecraftServer server, int radiusChunks) {
        ServerWorld world = server.getOverworld();
        BlockPos spawn = world.getSpawnPoint().getPos();
        int spawnChunkX = spawn.getX() >> 4, spawnChunkZ = spawn.getZ() >> 4;
        record Nest(BlockPos pos, double distance, String biome, int bees) {}
        List<Nest> nests = new ArrayList<>();
        Map<String, Integer> biomes = new TreeMap<>();
        long started = System.nanoTime();
        for (int dx = -radiusChunks; dx <= radiusChunks; dx++) {
            for (int dz = -radiusChunks; dz <= radiusChunks; dz++) {
                WorldChunk chunk = world.getChunk(spawnChunkX + dx, spawnChunkZ + dz);
                BlockPos center = chunk.getPos().getCenterAtY(world.getTopYInclusive() - 1);
                int surface = world.getTopY(net.minecraft.world.Heightmap.Type.MOTION_BLOCKING, center.getX(), center.getZ());
                biomes.merge(biomeName(world, center.withY(surface)), 1, Integer::sum);
                for (BlockEntity entity : chunk.getBlockEntities().values()) {
                    if (entity instanceof BeehiveBlockEntity hive && hive.getCachedState().isOf(Blocks.BEE_NEST)) {
                        BlockPos pos = hive.getPos();
                        nests.add(new Nest(pos, Math.sqrt(pos.getSquaredDistance(spawn)), biomeName(world, pos),
                                hive.getBeeCount()));
                    }
                }
            }
        }
        nests.sort(Comparator.comparingDouble(Nest::distance));
        StringBuilder out = new StringBuilder();
        out.append("seed ").append(world.getSeed()).append('\n');
        out.append("spawn ").append(spawn.getX()).append(' ').append(spawn.getY()).append(' ').append(spawn.getZ())
                .append(" (").append(biomeName(world, spawn)).append(")\n");
        out.append("radius ").append(radiusChunks * 16).append(" blocks, generated in ")
                .append((System.nanoTime() - started) / 1_000_000_000).append(" s\n");
        out.append("nests ").append(nests.size()).append(", bees inside ")
                .append(nests.stream().mapToInt(Nest::bees).sum()).append('\n');
        for (Nest nest : nests) {
            out.append(String.format("  nest %d %d %d  dist %.0f  %s  bees %d%n", nest.pos.getX(), nest.pos.getY(),
                    nest.pos.getZ(), nest.distance, nest.biome, nest.bees));
        }
        out.append("biomes (chunks)\n");
        biomes.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .forEach(entry -> out.append("  ").append(entry.getKey()).append(' ').append(entry.getValue()).append('\n'));
        try {
            Files.writeString(Path.of("scout.txt"), out);
        } catch (IOException e) {
            LOGGER.error("Could not write scout.txt", e);
        }
        LOGGER.info("Seed scout done:\n{}", out);
        // Leave the saved world ready to play test in: morning, clear weather, daylight held.
        world.setTimeOfDay(1500);
        world.setWeather(200_000, 0, false, false);
        world.getGameRules().setValue(GameRules.ADVANCE_TIME, false, server);
        server.stop(false);
    }

    private static String biomeName(ServerWorld world, BlockPos pos) {
        return world.getBiome(pos).getKey().map(RegistryKey::getValue).map(Object::toString).orElse("?")
                .replace("minecraft:", "");
    }
}
