package dev.beechat;

import dev.beechat.brain.BeeBrain;
import dev.beechat.brain.LlmBrain;
import dev.beechat.brain.StubBrain;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.entity.passive.BeeEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

public final class BeeChatClient implements ClientModInitializer {
    static final Logger LOGGER = LoggerFactory.getLogger("BeeChat");

    private static volatile BeeBrain brain = new StubBrain();
    private static BeeScheduler scheduler;

    /** Installs the brain used by future requests. Its respond method runs on the BeeChat worker. */
    public static void setBrain(BeeBrain replacement) {
        brain = Objects.requireNonNull(replacement);
    }

    static BeeBrain brain() {
        return brain;
    }

    /** Looks up a bubble during client render-state extraction. */
    public static BeeBubble bubbleFor(BeeEntity bee) {
        return scheduler == null ? null : scheduler.bubbleFor(bee);
    }

    private static void installBrain(String model) {
        String file = switch (model.toLowerCase(java.util.Locale.ROOT)) {
            case "stub" -> null;
            case "1m" -> "BeeLLM-2.0-1M-Mood";
            default -> "BeeLLM-2.0-12M-Mood";
        };
        if (file == null) {
            return;
        }
        LlmBrain llm = new LlmBrain(file);
        Thread loader = new Thread(() -> {
            try {
                long start = System.nanoTime();
                llm.engine();
                setBrain(llm);
                LOGGER.info("BeeChat loaded {} in {} ms", file, (System.nanoTime() - start) / 1_000_000);
            } catch (RuntimeException e) {
                LOGGER.error("BeeChat could not load {}; using canned replies", file, e);
            }
        }, "BeeChat model loader");
        loader.setDaemon(true);
        loader.start();
    }

    @Override
    public void onInitializeClient() {
        BeeChatConfig config = BeeChatConfig.load();
        if (config.enabled) {
            installBrain(config.model);
            scheduler = new BeeScheduler(config);
            ClientTickEvents.END_CLIENT_TICK.register(scheduler::tick);
            ClientLifecycleEvents.CLIENT_STOPPING.register(client -> scheduler.close());
        }
    }
}
