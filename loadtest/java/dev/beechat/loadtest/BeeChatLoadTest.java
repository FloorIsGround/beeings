package dev.beechat.loadtest;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import dev.beechat.BeeChatServer;
import dev.beechat.loadtestmixin.LoadtestBeeChatServerAccessor;
import dev.beechat.loadtestmixin.LoadtestBeeReactionsAccessor;
import dev.beechat.brain.BeeBrain;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.entity.FakePlayer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PlayerLookup;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Blocks;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.passive.BeeEntity;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.server.network.ChunkFilter;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.Heightmap;
import net.minecraft.world.rule.GameRules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Headless dedicated-server load harness. Scenario selection happens through the
 * "beechat.loadtest.args" system property (see {@link LoadtestArgs}); the mod's config file
 * (written by the driver) selects the model and whether BeeChat is enabled at all.
 *
 * <p>Phases: SETUP (force-load chunks, build the layout, spawn bees and fake players)
 * -> WARMUP (steady state, model loads here) -> WINDOW (measurement) -> write results.json, stop.
 */
public final class BeeChatLoadTest implements DedicatedServerModInitializer {
    static final Logger LOGGER = LoggerFactory.getLogger("BeeChatLoadTest");

    private static final int SETUP_TIMEOUT_TICKS = 600;
    private static final int SPREAD_SPACING = 8;

    private enum Phase { SETUP, WARMUP, WINDOW, DONE }

    private LoadtestArgs args;
    private MinecraftServer server;
    private ServerWorld world;
    private int surfaceY;
    private BlockPos center;
    private final List<ChunkPos> wantedChunks = new ArrayList<>();
    private Phase phase = Phase.SETUP;
    private int phaseTicks;
    private Recording recording;
    private final StateSampler sampler = new StateSampler();
    private final List<StateSampler.Snapshot> stateSamples = new ArrayList<>();
    private final List<Long> msptNanos = new ArrayList<>(2048);
    private final List<Long> averageTickTimeMs = new ArrayList<>(64);
    private final List<FakePlayer> players = new ArrayList<>();

    @Override
    public void onInitializeServer() {
        String scout = System.getProperty("beechat.scout", "");
        if (!scout.isBlank()) { // seed scouting instead of a load scenario
            ServerLifecycleEvents.SERVER_STARTED.register(started -> SeedScout.run(started, Integer.parseInt(scout.strip())));
            return;
        }
        args = LoadtestArgs.parse(System.getProperty("beechat.loadtest.args", ""));
        ServerLifecycleEvents.SERVER_STARTED.register(this::begin);
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
        ServerLifecycleEvents.SERVER_STOPPING.register(this::onStopping);
    }

    private void begin(MinecraftServer started) {
        server = started;
        world = server.getOverworld();
        String name = System.getProperty("beechat.loadtest.name", "adhoc");
        LOGGER.info("BeeChat load test '{}' starting: {}", name, args.describe());
        Object reactions = LoadtestBeeChatServerAccessor.beechat$loadtest$servers().get(server);
        if (reactions != null) {
            LoadtestCounters.bindToRunningServer(reactions);
        }

        world.getGameRules().setValue(GameRules.DO_MOB_SPAWNING, false, server);
        world.getGameRules().setValue(GameRules.ADVANCE_WEATHER, false, server);
        world.getGameRules().setValue(GameRules.ADVANCE_TIME, false, server);
        // 1000 bees in the 11x11 farm otherwise die to cramming, so on/off runs would compare different bee counts.
        world.getGameRules().setValue(GameRules.MAX_ENTITY_CRAMMING, 0, server);
        world.setTimeOfDay(6000L); // noon: no night or rain events before the rain scenario

        center = world.getSpawnPoint().getPos();
        surfaceY = world.getTopY(Heightmap.Type.MOTION_BLOCKING, center.getX(), center.getZ());
        int side = Math.max(1, (int) Math.ceil(Math.sqrt(Math.max(1, args.bees))));
        int radiusChunks = args.layout.equals("spread")
                ? (int) Math.ceil(side * SPREAD_SPACING / 32.0) + 1
                : 2;
        int cx = center.getX() >> 4;
        int cz = center.getZ() >> 4;
        for (int dx = -radiusChunks; dx <= radiusChunks; dx++) {
            for (int dz = -radiusChunks; dz <= radiusChunks; dz++) {
                world.setChunkForced(cx + dx, cz + dz, true);
                wantedChunks.add(new ChunkPos(cx + dx, cz + dz));
            }
        }
    }

    private void tick(MinecraftServer ignored) {
        if (phase == Phase.DONE) return;
        phaseTicks++;
        driveFakePlayers();
        switch (phase) {
            case SETUP -> setupTick();
            case WARMUP -> warmupTick();
            case WINDOW -> windowTick();
            case DONE -> { }
        }
    }

    /**
     * Fake players have no client to acknowledge chunk batches, so their ChunkDataSender would
     * stall and the player would never count as "tracking" the chunks. Drive it manually:
     * flush one batch per tick and acknowledge it, like a fast real client would.
     */
    private void driveFakePlayers() {
        for (FakePlayer player : players) {
            var sender = player.networkHandler.chunkDataSender;
            sender.sendChunkBatches(player);
            sender.onAcknowledgeChunks(64.0f);
        }
    }

    private void setupTick() {
        for (ChunkPos chunk : wantedChunks) {
            if (!world.getChunkManager().isChunkLoaded(chunk.x, chunk.z)) {
                if (phaseTicks <= SETUP_TIMEOUT_TICKS) {
                    return;
                }
                LOGGER.warn("Chunks not loaded after {} ticks; building layout anyway", phaseTicks);
                break;
            }
        }
        try {
            build();
        } catch (Exception e) {
            LOGGER.error("Load test setup failed", e);
            finish("setup-failed");
            return;
        }
        phase = Phase.WARMUP;
        phaseTicks = 0;
    }

    private void warmupTick() {
        movePlayers();
        if (phaseTicks < args.warmupTicks) return;
        LoadtestCounters.resetWindow();
        msptNanos.clear();
        stateSamples.clear();
        if (args.rain) world.setWeather(0, 60000, true, false);
        if (args.jfr) {
            recording = Recording.start(FabricLoader.getInstance().getGameDir().resolve("loadtest.jfr"));
        }
        LOGGER.info("Window starts: {} bees, {} fake players (world players: {}), first bee tracked by {} players",
                countBees(), players.size(), world.getPlayers().size(), playersTrackingFirstBee());
        phase = Phase.WINDOW;
        phaseTicks = 0;
    }

    private void windowTick() {
        movePlayers();
        if (phaseTicks % 100 == 0) {
            for (long value : server.getTickTimes()) {
                if (value > 0) msptNanos.add(value);
            }
        }
        if (phaseTicks % 20 == 0) {
            averageTickTimeMs.add((long) server.getAverageTickTime());
            Object reactions = LoadtestBeeChatServerAccessor.beechat$loadtest$servers().get(server);
            if (reactions != null) {
                try {
                    stateSamples.add(sampler.sample(((LoadtestBeeReactionsAccessor) reactions)
                            .beechat$loadtest$states(), world.getTime()));
                } catch (ReflectiveOperationException e) {
                    LOGGER.warn("State sampling failed", e);
                }
            }
        }
        if (phaseTicks >= args.windowTicks) {
            finish("done");
        }
    }

    private void build() {
        if (args.layout.equals("dense")) {
            buildDenseFarm();
            spawnDenseBees(args.bees);
        } else {
            spawnSpreadBees(args.bees);
        }
        int viewDistance = server.getPlayerManager().getViewDistance();
        for (int i = 0; i < args.players; i++) {
            double angle = 2 * Math.PI * i / Math.max(1, args.players);
            double px = center.getX() + 0.5 + Math.cos(angle) * 2;
            double pz = center.getZ() + 0.5 + Math.sin(angle) * 2;
            FakePlayer player = FakePlayer.get(world, new GameProfile(UUID.randomUUID(), "LoadBot" + i));
            player.refreshPositionAndAngles(px, surfaceY + 1, pz, 0, 0);
            // Fake players ignore all chunks by default; give them a normal view distance so they
            // track (and can be sent) entity packets like a real client would.
            player.setChunkFilter(ChunkFilter.cylindrical(player.getChunkPos(), viewDistance));
            // onPlayerConnected adds the entity itself; spawning it first made it a duplicate that got discarded.
            world.onPlayerConnected(player);
            players.add(player);
        }
        for (FakePlayer player : players) {
            world.getChunkManager().chunkLoadingManager.updatePosition(player);
        }
        // Wrap the configured brain through the public API: times inference, optionally adds GO_TO replies.
        Object reactions = LoadtestBeeChatServerAccessor.beechat$loadtest$servers().get(server);
        if (reactions != null) {
            BeeBrain current = ((LoadtestBeeReactionsAccessor) reactions).beechat$loadtest$brain();
            BeeChatServer.setBrain(server, new TimingBrain(current, args.goProb));
            LOGGER.info("Installed timing brain over {} (GO_TO action probability {})",
                    current.getClass().getSimpleName(), args.goProb);
        } else {
            LOGGER.warn("BeeChat reactions not found; is the mod enabled in config/beechat.json?");
        }
        if (args.bees > 0) {
            // Warm the lazy model load during warmup: one pig arrival at the centre.
            var pig = EntityType.PIG.create(world, SpawnReason.COMMAND);
            if (pig != null) {
                pig.setAiDisabled(true);
                pig.setPersistent();
                pig.refreshPositionAndAngles(center.getX() + 0.5, surfaceY + 1, center.getZ() + 0.5, 0, 0);
                world.spawnEntity(pig);
            }
        }
    }

    private void buildDenseFarm() {
        int minX = center.getX() - 6, maxX = center.getX() + 6;
        int minZ = center.getZ() - 6, maxZ = center.getZ() + 6;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int y = surfaceY; y <= surfaceY + 5; y++) {
                    boolean wall = x == minX || x == maxX || z == minZ || z == maxZ;
                    if (wall || y == surfaceY + 5) {
                        world.setBlockState(new BlockPos(x, y, z), Blocks.GLASS.getDefaultState());
                    }
                }
            }
        }
        for (int[] corner : new int[][] {{-3, -3}, {-3, 3}, {3, -3}, {3, 3}}) {
            world.setBlockState(new BlockPos(center.getX() + corner[0], surfaceY, center.getZ() + corner[1]),
                    Blocks.BEEHIVE.getDefaultState());
        }
        for (int i = 0; i < 8; i++) {
            double angle = Math.PI / 4 * i;
            BlockPos pos = BlockPos.ofFloored(center.getX() + Math.cos(angle) * 4,
                    surfaceY, center.getZ() + Math.sin(angle) * 4);
            if (world.getBlockState(pos).isAir()) {
                world.setBlockState(pos, Blocks.DANDELION.getDefaultState());
            }
        }
    }

    private void spawnDenseBees(int count) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int i = 0; i < count; i++) {
            double gx = center.getX() - 4 + random.nextDouble(8);
            double gz = center.getZ() - 4 + random.nextDouble(8);
            double gy = surfaceY + 1 + random.nextDouble(3);
            spawnBee(gx, gy, gz);
        }
        LOGGER.info("Spawned {} bees in the dense farm", countBees());
    }

    private void spawnSpreadBees(int count) {
        int side = Math.max(1, (int) Math.ceil(Math.sqrt(Math.max(1, count))));
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int i = 0; i < count; i++) {
            int col = i % side, row = i / side;
            double gx = center.getX() + (col - (side - 1) / 2.0) * SPREAD_SPACING + random.nextDouble(-1.5, 1.5);
            double gz = center.getZ() + (row - (side - 1) / 2.0) * SPREAD_SPACING + random.nextDouble(-1.5, 1.5);
            int top = world.getTopY(Heightmap.Type.MOTION_BLOCKING, (int) gx, (int) gz);
            BlockPos flower = new BlockPos((int) gx, top - 1, (int) gz).up();
            if (world.getBlockState(flower).isAir()) {
                world.setBlockState(flower, Blocks.DANDELION.getDefaultState());
            }
            spawnBee(gx, top + 1, gz);
        }
        LOGGER.info("Spawned {} bees across the meadow", countBees());
    }

    private void spawnBee(double x, double y, double z) {
        BeeEntity bee = EntityType.BEE.create(world, SpawnReason.COMMAND);
        bee.setPersistent();
        bee.refreshPositionAndAngles(x, y, z, ThreadLocalRandom.current().nextFloat() * 360, 0);
        world.spawnEntity(bee);
    }

    private void movePlayers() {
        if (players.isEmpty()) return;
        double angle = (world.getTime() % 360) * Math.PI / 180;
        double px = center.getX() + 0.5 + Math.cos(angle) * 3.5;
        double pz = center.getZ() + 0.5 + Math.sin(angle) * 3.5;
        players.get(0).refreshPositionAndAngles(px, surfaceY + 1, pz, 0, 0);
        world.getChunkManager().chunkLoadingManager.updatePosition(players.get(0));
    }

    private int countBees() {
        return world.getEntitiesByClass(BeeEntity.class, Box.enclosing(center, center).expand(256), b -> true).size();
    }

    private int playersTrackingFirstBee() {
        return world.getEntitiesByClass(BeeEntity.class, Box.enclosing(center, center).expand(16), b -> true)
                .stream().findFirst().map(bee -> PlayerLookup.tracking(bee).size()).orElse(0);
    }

    private void finish(String reason) {
        phase = Phase.DONE;
        if (recording != null) {
            recording.stop();
            recording = null;
        }
        try {
            System.gc();
            System.gc();
            Thread.sleep(100);
            System.gc();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Path out = writeResults(reason);
        LOGGER.info("BeeChat load test finished ({}); results at {}", reason, out);
        server.stop(false);
    }

    private void onStopping(MinecraftServer stopping) {
        if (recording != null) {
            recording.stop();
            recording = null;
        }
    }

    private Path writeResults(String reason) {
        long seconds = Math.max(1, args.windowTicks / 20);
        JsonObject root = new JsonObject();
        root.addProperty("name", System.getProperty("beechat.loadtest.name", "adhoc"));
        root.addProperty("reason", reason);
        root.addProperty("args", args.describe());
        root.addProperty("bees", args.bees);
        root.addProperty("layout", args.layout);
        root.addProperty("players", args.players);
        root.addProperty("model", args.model);
        root.addProperty("rain", args.rain);
        root.addProperty("jfr", args.jfr);
        root.addProperty("windowSeconds", seconds);

        JsonObject worldStats = new JsonObject();
        worldStats.addProperty("beesAlive", countBees());
        worldStats.addProperty("playersTrackingFirstBee", playersTrackingFirstBee());
        root.add("world", worldStats);

        JsonObject mspt = new JsonObject();
        mspt.addProperty("samples", msptNanos.size());
        if (!msptNanos.isEmpty()) {
            mspt.addProperty("meanMs", round(Stats.mean(msptNanos) / 1_000_000.0));
            mspt.addProperty("p50Ms", round(Stats.percentile(msptNanos, 0.50) / 1_000_000.0));
            mspt.addProperty("p95Ms", round(Stats.percentile(msptNanos, 0.95) / 1_000_000.0));
            mspt.addProperty("maxMs", round(Stats.max(msptNanos) / 1_000_000.0));
        }
        root.add("mspt", mspt);

        JsonObject counters = new JsonObject();
        counters.addProperty("observations", LoadtestCounters.OBSERVATIONS.get());
        counters.addProperty("broadcasts", LoadtestCounters.BROADCASTS.get());
        counters.addProperty("creatureNearAttempts", LoadtestCounters.CREATURE_NEAR.get());
        counters.addProperty("submitted", LoadtestCounters.SUBMITTED.get());
        counters.addProperty("finished", LoadtestCounters.FINISHED.get());
        counters.addProperty("bubbles", LoadtestCounters.BUBBLES.get());
        counters.addProperty("directives", LoadtestCounters.DIRECTIVES.get());
        root.add("counters", counters);

        JsonObject rates = new JsonObject();
        rates.addProperty("observationsPerSec", round(LoadtestCounters.OBSERVATIONS.get() / (double) seconds));
        rates.addProperty("submittedPerSec", round(LoadtestCounters.SUBMITTED.get() / (double) seconds));
        rates.addProperty("finishedPerSec", round(LoadtestCounters.FINISHED.get() / (double) seconds));
        rates.addProperty("bubblesPerSec", round(LoadtestCounters.BUBBLES.get() / (double) seconds));
        rates.addProperty("directivesPerSec", round(LoadtestCounters.DIRECTIVES.get() / (double) seconds));
        root.add("rates", rates);

        JsonObject latency = new JsonObject();
        latency.add("submitToFinishMs", latencyStats(LoadtestCounters.SUBMIT_TO_FINISH_MS));
        latency.add("inferenceMs", latencyStats(LoadtestCounters.INFERENCE_MS));
        root.add("latency", latency);

        JsonObject state = new JsonObject();
        if (!stateSamples.isEmpty()) {
            state.addProperty("trackedBees", stateSamples.getLast().tracked);
            state.addProperty("avgPending", round(stateSamples.stream().mapToInt(s -> s.pending).average().orElse(0)));
            state.addProperty("avgPendingExpired",
                    round(stateSamples.stream().mapToInt(s -> s.pendingExpired).average().orElse(0)));
            state.addProperty("maxPendingAgeTicks",
                    stateSamples.stream().mapToLong(s -> s.pendingMaxAgeTicks).max().orElse(0));
            state.addProperty("avgInFlight", round(stateSamples.stream().mapToInt(s -> s.inFlight).average().orElse(0)));
        }
        root.add("state", state);

        var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        JsonObject heapJson = new JsonObject();
        heapJson.addProperty("usedAfterGcMb", round(heap.getUsed() / 1048576.0));
        heapJson.addProperty("committedMb", round(heap.getCommitted() / 1048576.0));
        root.add("heap", heapJson);
        root.addProperty("averageTickTimeMsLast",
                averageTickTimeMs.isEmpty() ? 0 : averageTickTimeMs.getLast());

        Gson gson = new GsonBuilder().setPrettyPrinting().create();
        try {
            Path out = FabricLoader.getInstance().getGameDir().resolve("results.json");
            Files.createDirectories(out.getParent());
            Files.writeString(out, gson.toJson(root));
            return out;
        } catch (Exception e) {
            LOGGER.error("Could not write results.json", e);
            return Path.of("results.json-unwritten");
        }
    }

    private static JsonObject latencyStats(List<Long> millis) {
        JsonObject json = new JsonObject();
        List<Long> copy;
        synchronized (millis) {
            copy = new ArrayList<>(millis);
        }
        json.addProperty("n", copy.size());
        if (!copy.isEmpty()) {
            json.addProperty("meanMs", round(Stats.mean(copy)));
            json.addProperty("p50Ms", round(Stats.percentile(copy, 0.50)));
            json.addProperty("p95Ms", round(Stats.percentile(copy, 0.95)));
            json.addProperty("maxMs", round(Stats.max(copy)));
        }
        return json;
    }

    private static double round(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }

    /** Simple JFR wrapper started and stopped around the measurement window. */
    private static final class Recording {
        private final jdk.jfr.Recording delegate;

        private Recording(jdk.jfr.Recording delegate) {
            this.delegate = delegate;
        }

        static Recording start(Path destination) {
            try {
                jdk.jfr.Recording recording = new jdk.jfr.Recording();
                recording.setName("beechat-loadtest");
                recording.enable("jdk.ExecutionSample").withPeriod(java.time.Duration.ofMillis(10));
                recording.enable("jdk.NativeMethodSample").withPeriod(java.time.Duration.ofMillis(20));
                recording.enable("jdk.ObjectAllocationSample").withPeriod(java.time.Duration.ofMillis(10));
                recording.setDestination(destination);
                recording.start();
                LOGGER.info("JFR recording started: {}", destination);
                return new Recording(recording);
            } catch (Exception e) {
                LOGGER.warn("JFR recording unavailable", e);
                return null;
            }
        }

        void stop() {
            try {
                delegate.stop(); // flushes to the destination
                LOGGER.info("JFR recording written");
            } catch (Exception e) {
                LOGGER.warn("JFR stop failed", e);
            }
        }
    }
}
