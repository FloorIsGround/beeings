package dev.beechat;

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

final class BeeChatConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    boolean enabled = true;
    double radius = 16.0;
    double cooldownSeconds = 8.0;
    int maxConcurrent = 2;
    double bubbleDurationSeconds = 4.0;
    /** Bundled BeeLLM model: "12m" (default, livelier) or "1m" (smaller, faster), or "stub" for canned replies. */
    String model = "12m";

    static BeeChatConfig load() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve("beechat.json");
        try (Reader reader = Files.newBufferedReader(path)) {
            BeeChatConfig config = GSON.fromJson(reader, BeeChatConfig.class);
            if (config != null) {
                config.radius = bounded(config.radius, 1, 64, 16);
                config.cooldownSeconds = bounded(config.cooldownSeconds, 0, 300, 8);
                config.maxConcurrent = Math.clamp(config.maxConcurrent, 1, 16);
                config.bubbleDurationSeconds = bounded(config.bubbleDurationSeconds, 0.5, 60, 4);
                if (config.model == null) config.model = "12m";
                return config;
            }
            BeeChatClient.LOGGER.warn("Empty BeeChat config at {}. Using defaults.", path);
        } catch (NoSuchFileException missing) {
            BeeChatConfig defaults = new BeeChatConfig();
            try {
                Files.createDirectories(path.getParent());
                try (Writer writer = Files.newBufferedWriter(path)) {
                    GSON.toJson(defaults, writer);
                }
            } catch (IOException e) {
                BeeChatClient.LOGGER.warn("Could not write default BeeChat config at {}", path, e);
            }
            return defaults;
        } catch (IOException | JsonParseException e) {
            BeeChatClient.LOGGER.warn("Could not read BeeChat config at {}. Using defaults.", path, e);
        }
        return new BeeChatConfig();
    }

    private static double bounded(double value, double min, double max, double fallback) {
        return Double.isFinite(value) ? Math.clamp(value, min, max) : fallback;
    }
}
