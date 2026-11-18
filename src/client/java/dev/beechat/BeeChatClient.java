package dev.beechat;

import dev.beechat.brain.BeeBrain;
import dev.beechat.brain.BeeReply;
import dev.beechat.network.BeePayloads;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.passive.BeeEntity;

import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;

public final class BeeChatClient implements ClientModInitializer {
    private static volatile BeeBrain brain;
    private static BeeScheduler scheduler;
    private static final Map<BeeEntity, ServerReaction> reactions = new WeakHashMap<>();
    private static boolean receivedServerReaction;

    /** Installs the brain used by future client fallback requests. */
    public static void setBrain(BeeBrain replacement) {
        brain = Objects.requireNonNull(replacement);
    }

    static BeeBrain brain() {
        return brain;
    }

    public static BeeBubble bubbleFor(BeeEntity bee) {
        if (serverAuthoritative()) {
            ServerReaction response = reactions.get(bee);
            return response == null || !bee.isAlive() || bee.isInvisible() || response.bubble.expired(System.nanoTime())
                    ? null : response.bubble;
        }
        return scheduler == null ? null : scheduler.bubbleFor(bee);
    }

    public static float spinYaw(BeeEntity bee, float tickProgress) {
        ServerReaction response = reactions.get(bee);
        if (response == null || response.spinTicks == 0) return 0;
        float elapsed = bee.age - response.startAge + tickProgress;
        if (elapsed >= response.spinTicks) return 0;
        int turns = Math.max(1, response.spinTicks / 15);
        return 360 * turns * elapsed / response.spinTicks;
    }

    static boolean serverAuthoritative() {
        return receivedServerReaction || MinecraftClient.getInstance().getNetworkHandler() != null
                && ClientPlayNetworking.canSend(BeePayloads.Hello.ID);
    }

    @Override
    public void onInitializeClient() {
        BeeChatConfig config = BeeChatConfig.load();
        BeeBubble.style = BeeBubble.Style.of(config.bubbleStyle);
        BeeBubble.hideWithHud = config.hideBubblesWithHud;
        if (brain == null) brain = config.createBrain();
        if (config.enabled) {
            scheduler = new BeeScheduler(config);
            ClientTickEvents.END_CLIENT_TICK.register(scheduler::tick);
            ClientLifecycleEvents.CLIENT_STOPPING.register(client -> scheduler.close());
        }
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            receivedServerReaction = false;
            reactions.clear();
        });
        ClientPlayNetworking.registerGlobalReceiver(BeePayloads.Bubble.ID, (payload, context) -> {
            receivedServerReaction = true;
            if (!config.enabled || context.client().world == null
                    || !(context.client().world.getEntityById(payload.entityId()) instanceof BeeEntity bee)) return;
            BeeReply reply = new BeeReply(payload.mood(), payload.high(), payload.text());
            long duration = (long) (config.bubbleDurationSeconds * TimeUnit.SECONDS.toNanos(1));
            BeeBubble bubble = BeeBubble.create(reply, context.client().textRenderer, duration, config.radius * config.radius);
            reactions.put(bee, new ServerReaction(bubble, bee.age, Math.clamp(payload.spinTicks(), 0, 160)));
        });
    }

    private record ServerReaction(BeeBubble bubble, int startAge, int spinTicks) {}
}
