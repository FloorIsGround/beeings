package dev.beeings.loadtest;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import dev.beeings.BeeingsServer;
import dev.beeings.loadtestmixin.LoadtestBeeingsServerAccessor;
import dev.beeings.loadtestmixin.LoadtestBeeReactionsAccessor;
import dev.beeings.brain.BeeBrain;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.bee.Bee;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Headless dedicated-server load harness. Scenario selection happens through the
 * "beeings.loadtest.args" system property (see {@link LoadtestArgs}); the mod's config file
 * (written by the driver) selects the model and whether Beeings is enabled at all.
 *
 * <p>Phases: SETUP (force-load chunks, build the layout, spawn bees and fake players)
 * -> WARMUP (steady state, model loads here) -> WINDOW (measurement) -> write results.json, stop.
 *
 * <p>Loader-free: a vanilla mixin on {@code MinecraftServer} ({@code LoadtestServerMixin}) drives it, so the same
 * code measures Fabric, NeoForge and Forge. Each loader only adds a mod descriptor (loadtest/&lt;loader&gt;/).
 */
public final class BeeingsLoadTest {
    static final Logger LOGGER = LoggerFactory.getLogger("BeeingsLoadTest");

    private static final int SETUP_TIMEOUT_TICKS = 600;
    private static final int SPREAD_SPACING = 8;

    private enum Phase { SETUP, WARMUP, WINDOW, DONE }

    private LoadtestArgs args;
    private MinecraftServer server;
    private ServerLevel world;
    private int surfaceY;
    private BlockPos center;
    private final List<ChunkPos> wantedChunks = new ArrayList<>();
    private Phase phase = Phase.SETUP;
    private int phaseTicks;
    private int completedWindowTicks;
    private boolean jfrActive;
    private Recording recording;
    private final StateSampler sampler = new StateSampler();
    private final List<StateSampler.Snapshot> stateSamples = new ArrayList<>();
    private final List<Long> msptNanos = new ArrayList<>(2048);
    private final List<Long> averageTickTimeMs = new ArrayList<>(64);
    private final List<LoadBot> players = new ArrayList<>();

    private static BeeingsLoadTest instance;
    private static boolean scouted;

    /** End of every server tick (vanilla mixin). The first call starts the scenario. */
    public static void serverTickEnd(MinecraftServer server) {
        if (!server.isDedicatedServer()) return;
        String scout = System.getProperty("beeings.scout", "");
        if (!scout.isBlank()) { // seed scouting instead of a load scenario
            if (!scouted) {
                scouted = true;
                SeedScout.run(server, Integer.parseInt(scout.strip()));
            }
            return;
        }
        if (instance == null) {
            instance = new BeeingsLoadTest();
            instance.args = LoadtestArgs.parse(System.getProperty("beeings.loadtest.args", ""));
            instance.begin(server);
        }
        instance.tick(server);
    }

    /** Start of server shutdown (vanilla mixin). */
    public static void serverStopping(MinecraftServer server) {
        if (instance != null) instance.onStopping(server);
    }

    private void begin(MinecraftServer started) {
        server = started;
        world = server.overworld();
        String name = System.getProperty("beeings.loadtest.name", "adhoc");
        LOGGER.info("Beeings load test '{}' starting: {}", name, args.describe());
        Object reactions = LoadtestBeeingsServerAccessor.beeings$loadtest$servers().get(server);
        if (reactions != null) {
            LoadtestCounters.bindToRunningServer(reactions);
        }
        LoadBot.installPlatformFilter();

        world.getGameRules().set(GameRules.SPAWN_MOBS, false, server);
        world.getGameRules().set(GameRules.ADVANCE_WEATHER, false, server);
        world.getGameRules().set(GameRules.ADVANCE_TIME, false, server);
        // 1000 bees in the 11x11 farm otherwise die to cramming, so on/off runs would compare different bee counts.
        world.getGameRules().set(GameRules.MAX_ENTITY_CRAMMING, 0, server);
        world.setDayTime(6000L); // noon: no night or rain events before the rain scenario

        center = world.getRespawnData().pos();
        surfaceY = world.getHeight(Heightmap.Types.MOTION_BLOCKING, center.getX(), center.getZ());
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
        for (LoadBot player : players) {
            var sender = player.connection.chunkSender;
            sender.sendNextChunks(player);
            sender.onChunkBatchReceivedByClient(64.0f);
        }
    }

    private void setupTick() {
        for (ChunkPos chunk : wantedChunks) {
            if (!world.getChunkSource().hasChunk(chunk.x, chunk.z)) {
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
        if (args.rain) world.setWeatherParameters(0, 60000, true, false);
        if (args.jfr) {
            recording = Recording.start(gameDir(server).resolve("loadtest.jfr"));
            jfrActive = recording != null;
        } else {
            jfrActive = false;
        }
        LOGGER.info("Window starts: {} bees, {} fake players (world players: {}), first bee tracked by {} players",
                countBees(), players.size(), world.players().size(), playersTrackingFirstBee());
        phase = Phase.WINDOW;
        phaseTicks = 0;
        completedWindowTicks = 0;
    }

    private void windowTick() {
        movePlayers();
        completedWindowTicks = phaseTicks;
        if (phaseTicks % 100 == 0) {
            for (long value : server.getTickTimesNanos()) {
                if (value > 0) msptNanos.add(value);
            }
        }
        if (phaseTicks % 20 == 0) {
            averageTickTimeMs.add((long) server.getCurrentSmoothedTickTime());
            Object reactions = LoadtestBeeingsServerAccessor.beeings$loadtest$servers().get(server);
            if (reactions != null) {
                try {
                    stateSamples.add(sampler.sample(((LoadtestBeeReactionsAccessor) reactions)
                            .beeings$loadtest$states(), world.getGameTime()));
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
        int viewDistance = server.getPlayerList().getViewDistance();
        for (int i = 0; i < args.players; i++) {
            double angle = 2 * Math.PI * i / Math.max(1, args.players);
            double px = center.getX() + 0.5 + Math.cos(angle) * 2;
            double pz = center.getZ() + 0.5 + Math.sin(angle) * 2;
            LoadBot player = new LoadBot(world, new GameProfile(UUID.randomUUID(), "LoadBot" + i));
            player.snapTo(px, surfaceY + 1, pz, 0, 0);
            // Fake players ignore all chunks by default; give them a normal view distance so they
            // track (and can be sent) entity packets like a real client would.
            player.setChunkTrackingView(ChunkTrackingView.of(player.chunkPosition(), viewDistance));
            // onPlayerConnected adds the entity itself; spawning it first made it a duplicate that got discarded.
            world.addNewPlayer(player);
            players.add(player);
        }
        for (LoadBot player : players) {
            world.getChunkSource().chunkMap.move(player);
        }
        // Wrap the configured brain through the public API: times inference, optionally adds GO_TO replies.
        Object reactions = LoadtestBeeingsServerAccessor.beeings$loadtest$servers().get(server);
        if (reactions != null) {
            BeeBrain current = ((LoadtestBeeReactionsAccessor) reactions).beeings$loadtest$brain();
            BeeingsServer.setBrain(server, new TimingBrain(current, args.goProb));
            LOGGER.info("Installed timing brain over {} (GO_TO action probability {})",
                    current.getClass().getSimpleName(), args.goProb);
        } else {
            LOGGER.warn("Beeings reactions not found; is the mod enabled in config/beeings.json?");
        }
        if (args.bees > 0) {
            // Warm the lazy model load during warmup: one pig arrival at the centre.
            var pig = EntityType.PIG.create(world, EntitySpawnReason.COMMAND);
            if (pig != null) {
                pig.setNoAi(true);
                pig.setPersistenceRequired();
                pig.snapTo(center.getX() + 0.5, surfaceY + 1, center.getZ() + 0.5, 0, 0);
                world.addFreshEntity(pig);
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
                        world.setBlockAndUpdate(new BlockPos(x, y, z), Blocks.GLASS.defaultBlockState());
                    }
                }
            }
        }
        for (int[] corner : new int[][] {{-3, -3}, {-3, 3}, {3, -3}, {3, 3}}) {
            world.setBlockAndUpdate(new BlockPos(center.getX() + corner[0], surfaceY, center.getZ() + corner[1]),
                    Blocks.BEEHIVE.defaultBlockState());
        }
        for (int i = 0; i < 8; i++) {
            double angle = Math.PI / 4 * i;
            BlockPos pos = BlockPos.containing(center.getX() + Math.cos(angle) * 4,
                    surfaceY, center.getZ() + Math.sin(angle) * 4);
            if (world.getBlockState(pos).isAir()) {
                world.setBlockAndUpdate(pos, Blocks.DANDELION.defaultBlockState());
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
            int top = world.getHeight(Heightmap.Types.MOTION_BLOCKING, (int) gx, (int) gz);
            BlockPos flower = new BlockPos((int) gx, top - 1, (int) gz).above();
            if (world.getBlockState(flower).isAir()) {
                world.setBlockAndUpdate(flower, Blocks.DANDELION.defaultBlockState());
            }
            spawnBee(gx, top + 1, gz);
        }
        LOGGER.info("Spawned {} bees across the meadow", countBees());
    }

    private void spawnBee(double x, double y, double z) {
        Bee bee = EntityType.BEE.create(world, EntitySpawnReason.COMMAND);
        bee.setPersistenceRequired();
        bee.snapTo(x, y, z, ThreadLocalRandom.current().nextFloat() * 360, 0);
        world.addFreshEntity(bee);
    }

    private void movePlayers() {
        if (players.isEmpty()) return;
        double angle = (world.getGameTime() % 360) * Math.PI / 180;
        double px = center.getX() + 0.5 + Math.cos(angle) * 3.5;
        double pz = center.getZ() + 0.5 + Math.sin(angle) * 3.5;
        players.get(0).snapTo(px, surfaceY + 1, pz, 0, 0);
        world.getChunkSource().chunkMap.move(players.get(0));
    }

    private int countBees() {
        return world.getEntitiesOfClass(Bee.class, AABB.encapsulatingFullBlocks(center, center).inflate(256), b -> true).size();
    }

    private int playersTrackingFirstBee() {
        return world.getEntitiesOfClass(Bee.class, AABB.encapsulatingFullBlocks(center, center).inflate(16), b -> true)
                .stream().findFirst().map(bee -> world.getChunkSource().chunkMap.getPlayers(bee.chunkPosition(), false).size()).orElse(0);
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
        LOGGER.info("Beeings load test finished ({}); results at {}", reason, out);
        server.halt(false);
    }

    private void onStopping(MinecraftServer stopping) {
        if (recording != null) {
            recording.stop();
            recording = null;
        }
        if (phase != Phase.DONE && server != null) {
            phase = Phase.DONE;
            writeResults("interrupted");
        }
    }

    private Path writeResults(String reason) {
        long seconds = Math.max(1, args.windowTicks / 20);
        int expectedSamples = (args.windowTicks / 100) * 100;
        JsonObject root = new JsonObject();
        root.addProperty("name", System.getProperty("beeings.loadtest.name", "adhoc"));
        root.addProperty("reason", reason);
        root.addProperty("args", args.describe());
        root.addProperty("bees", args.bees);
        root.addProperty("layout", args.layout);
        root.addProperty("players", args.players);
        root.addProperty("model", args.model);
        root.addProperty("rain", args.rain);
        root.addProperty("jfr", args.jfr);
        root.addProperty("jfrEnabled", args.jfr);
        root.addProperty("jfrRecorded", jfrActive);
        root.addProperty("loader", resolveLoader());
        root.addProperty("mcVersion", resolveMcVersion(server));
        root.addProperty("gitCommit", resolveGitCommit());
        root.addProperty("warmupTicks", args.warmupTicks);
        root.addProperty("windowTicks", args.windowTicks);
        root.addProperty("completedWindowTicks", completedWindowTicks);
        root.addProperty("completedSamples", msptNanos.size());
        root.addProperty("expectedSamples", expectedSamples);
        root.addProperty("windowSeconds", seconds);

        attachConfigProvenance(root, gameDir(server).resolve("config").resolve("beeings.json"));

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
            Path out = gameDir(server).resolve("results.json");
            Files.createDirectories(out.getParent());
            Files.writeString(out, gson.toJson(root));
            return out;
        } catch (Exception e) {
            LOGGER.error("Could not write results.json", e);
            return Path.of("results.json-unwritten");
        }
    }

    private static Path gameDir(MinecraftServer server) {
        return server.getServerDirectory().toAbsolutePath().normalize();
    }

    private static JsonObject latencyStats(List<Long> millis) {
        JsonObject json = new JsonObject();
        List<Long> copy;
        synchronized (millis) {
            copy = new ArrayList<>(millis);
        }
        json.addProperty("n", copy.size());
        if (!copy.isEmpty()) {
            long sum = 0;
            for (long v : copy) sum += v;
            json.addProperty("sumMs", sum);
            json.addProperty("meanMs", round(Stats.mean(copy)));
            json.addProperty("p50Ms", round(Stats.percentile(copy, 0.50)));
            json.addProperty("p95Ms", round(Stats.percentile(copy, 0.95)));
            json.addProperty("maxMs", round(Stats.max(copy)));
        }
        return json;
    }

    private static String resolveLoader() {
        String prop = System.getProperty("beeings.loadtest.loader", "").strip();
        if (!prop.isEmpty()) return prop;
        if (hasClass("net.fabricmc.loader.api.FabricLoader")) return "fabric";
        if (hasClass("net.neoforged.fml.ModList")) return "neoforge";
        if (hasClass("net.minecraftforge.fml.ModList")) return "forge";
        return "unknown";
    }

    private static boolean hasClass(String name) {
        try {
            Class.forName(name, false, BeeingsLoadTest.class.getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String resolveMcVersion(MinecraftServer server) {
        String prop = System.getProperty("beeings.loadtest.mcVersion", "").strip();
        if (!prop.isEmpty()) return prop;
        try {
            String ver = server.getServerVersion();
            if (ver != null && !ver.isBlank()) return ver;
        } catch (Throwable ignored) {
        }
        return "unknown";
    }

    private static String resolveGitCommit() {
        String prop = System.getProperty("beeings.loadtest.gitCommit", "").strip();
        return prop.isEmpty() ? "unknown" : prop;
    }

    private static void attachConfigProvenance(JsonObject root, Path configPath) {
        String propHash = System.getProperty("beeings.loadtest.configHash", "").strip();
        if (Files.isRegularFile(configPath)) {
            try {
                byte[] bytes = Files.readAllBytes(configPath);
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                String hash = HexFormat.of().formatHex(digest.digest(bytes));
                root.addProperty("configHash", hash);
                JsonElement parsed = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
                if (parsed.isJsonObject()) {
                    root.add("config", parsed.getAsJsonObject());
                }
                return;
            } catch (Exception e) {
                LOGGER.warn("Could not read config provenance from {}", configPath, e);
            }
        }
        root.addProperty("configHash", propHash.isEmpty() ? "missing" : propHash);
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
                recording.setName("beeings-loadtest");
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
