package dev.beechat;

import dev.beechat.brain.BeeBrain;
import dev.beechat.brain.LlmBrain;
import dev.beechat.brain.StubBrain;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Locale;

final class BeeChatConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    boolean enabled = true;
    double radius = 16.0;
    double cooldownSeconds = 6.0;
    boolean behaviours = true;
    double temperament = 0.3;
    private Integer maxConcurrent;
    Integer maxQueuedJobs;
    double bubbleDurationSeconds = 4.0;
    /** Client look: "outline" (no background, text outlined in a darker shade of its colour) or "plate" (dark plate). */
    String bubbleStyle = "outline";
    /** Hide bubbles along with the HUD when F1 is pressed; off so screenshots keep them. */
    boolean hideBubblesWithHud = false;
    /** Bees farther than this from every player stay quiet and cost nothing. */
    double playerRange = 24.0;
    /** Seconds between a bee's unprompted remarks (idle, weather, passing creatures). */
    double ambientCooldownSeconds = 25.0;
    /** Server-wide reply budget per second; 0 = automatic for the model (12m: 6, 1m: 20). */
    double maxRepliesPerSecond = 0;
    /** Bubbles that may be around one player at once; hurt/hive-broken/honey-taken bubbles always show. */
    int maxBubblesPerPlayer = 3;
    /** Chance a bee's unprompted remark takes the mood a nearby bee recently showed (never anger); 0 turns it off. */
    double moodSpreadChance = 0.2;
    /** Bundled BeeLLM model: "12m" (default, livelier) or "1m" (smaller, faster), or "stub" for canned replies. */
    String model = "12m";

    static BeeChatConfig load() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve("beechat.json");
        try (Reader reader = Files.newBufferedReader(path)) {
            BeeChatConfig config = GSON.fromJson(reader, BeeChatConfig.class);
            if (config != null) {
                config.radius = bounded(config.radius, 1, 64, 16);
                config.cooldownSeconds = bounded(config.cooldownSeconds, 0, 300, 6);
                config.bubbleDurationSeconds = bounded(config.bubbleDurationSeconds, 0.5, 60, 4);
                config.temperament = bounded(config.temperament, 0, 1, 0.3);
                config.playerRange = bounded(config.playerRange, 4, 128, 24);
                config.ambientCooldownSeconds = bounded(config.ambientCooldownSeconds, 0, 3600, 25);
                config.maxRepliesPerSecond = bounded(config.maxRepliesPerSecond, 0, 200, 0);
                config.maxBubblesPerPlayer = Math.clamp(config.maxBubblesPerPlayer, 1, 64);
                config.moodSpreadChance = bounded(config.moodSpreadChance, 0, 1, 0.2);
                if (config.model == null) config.model = "12m";
                return config;
            }
            BeeChatServer.LOGGER.warn("Empty BeeChat config at {}. Using defaults.", path);
        } catch (NoSuchFileException missing) {
            BeeChatConfig defaults = new BeeChatConfig();
            try {
                Files.createDirectories(path.getParent());
                try (Writer writer = Files.newBufferedWriter(path)) {
                    defaults.maxQueuedJobs = defaults.jobLimit();
                    GSON.toJson(defaults, writer);
                }
            } catch (IOException e) {
                BeeChatServer.LOGGER.warn("Could not write default BeeChat config at {}", path, e);
            }
            return defaults;
        } catch (IOException | JsonParseException e) {
            BeeChatServer.LOGGER.warn("Could not read BeeChat config at {}. Using defaults.", path, e);
        }
        return new BeeChatConfig();
    }

    int jobLimit() {
        Integer limit = maxQueuedJobs == null ? maxConcurrent : maxQueuedJobs;
        return limit == null ? 2 : Math.clamp(limit, 1, 16);
    }

    /** Replies per second the server may start; automatic budgets leave the model's core partly idle. */
    double repliesPerSecond() {
        if (maxRepliesPerSecond > 0) return maxRepliesPerSecond;
        return switch (model.toLowerCase(Locale.ROOT)) {
            case "1m", "stub" -> 20;
            default -> 6; // 12m: ~80 ms per reply, so ~half of one core
        };
    }

    BeeBrain createBrain() {
        return switch (model.toLowerCase(Locale.ROOT)) {
            case "stub" -> new StubBrain();
            case "1m" -> new LlmBrain("BeeLLM-2.0-1M-Mood");
            default -> new LlmBrain("BeeLLM-2.0-12M-Mood");
        };
    }

    private static double bounded(double value, double min, double max, double fallback) {
        return Double.isFinite(value) ? Math.clamp(value, min, max) : fallback;
    }
}
