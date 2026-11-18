package dev.beechat;

import dev.beechat.brain.BeeBrain;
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

    @Override
    public void onInitializeClient() {
        BeeChatConfig config = BeeChatConfig.load();
        if (config.enabled) {
            scheduler = new BeeScheduler(config);
            ClientTickEvents.END_CLIENT_TICK.register(scheduler::tick);
            ClientLifecycleEvents.CLIENT_STOPPING.register(client -> scheduler.close());
        }
    }
}
