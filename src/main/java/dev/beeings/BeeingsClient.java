package dev.beeings;

import dev.beeings.brain.BeeBrain;
import dev.beeings.brain.BeeReply;
import dev.beeings.network.BeePayloads;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.animal.bee.Bee;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Client-side hooks. Loader entrypoints forward their client events here; nothing in this class depends on a loader.
 */
public final class BeeingsClient {
    private static volatile BeeBrain brain;
    private static BeeScheduler scheduler;
    private static final Map<Bee, ServerReaction> reactions = new WeakHashMap<>();
    /** The connection whose server announced Beeings (or sent a bubble); a new connection starts on the fallback. */
    private static Object serverConnection;
    /** The connection seen on the last tick, to drop server bubbles from a previous one. */
    private static Object lastConnection;
    private static BeeingsConfig config;

    private BeeingsClient() {
    }

    /** Installs the brain used by future client fallback requests. */
    public static void setBrain(BeeBrain replacement) {
        brain = Objects.requireNonNull(replacement);
    }

    static BeeBrain brain() {
        return brain;
    }

    public static BeeBubble bubbleFor(Bee bee) {
        if (serverAuthoritative()) {
            ServerReaction response = reactions.get(bee);
            return response == null || !bee.isAlive() || bee.isInvisible() || response.bubble.expired(System.nanoTime())
                    ? null : response.bubble;
        }
        return scheduler == null ? null : scheduler.bubbleFor(bee);
    }

    public static float spinYaw(Bee bee, float tickProgress) {
        ServerReaction response = reactions.get(bee);
        if (response == null || response.spinTicks == 0) return 0;
        float elapsed = bee.tickCount - response.startAge + tickProgress;
        if (elapsed >= response.spinTicks) return 0;
        int turns = Math.max(1, response.spinTicks / 15);
        return 360 * turns * elapsed / response.spinTicks;
    }

    static boolean serverAuthoritative() {
        Object connection = Minecraft.getInstance().getConnection();
        return connection != null && connection == serverConnection;
    }

    /** Call once from the loader's client entrypoint, after the platform is installed. */
    public static void init() {
        config = BeeingsConfig.load();
        BeeBubble.style = BeeBubble.Style.of(config.bubbleStyle);
        BeeBubble.hideWithHud = config.hideBubblesWithHud;
        if (brain == null) brain = config.createBrain();
        if (config.enabled) scheduler = new BeeScheduler(config);
    }

    /** End of every client tick (driven by a mixin on {@code Minecraft.tick}, the same on every loader). */
    public static void tick(Minecraft client) {
        Object connection = client.getConnection();
        if (connection != lastConnection) {
            lastConnection = connection;
            reactions.clear();
        }
        if (scheduler != null) scheduler.tick(client);
    }

    public static void stopping() {
        if (scheduler != null) scheduler.close();
    }

    /** The server announced that it runs Beeings: hand bubbles over to it. Call on the client thread. */
    public static void helloReceived() {
        if (!serverAuthoritative()) LoggerFactory.getLogger("Beeings").info("Server runs Beeings; bubbles come from the server");
        serverConnection = Minecraft.getInstance().getConnection();
    }

    /** A bubble packet from the server; call on the client thread. */
    public static void bubbleReceived(BeePayloads.Bubble payload) {
        bubbleReceived(Minecraft.getInstance(), payload);
    }

    /** A bubble packet from the server; call on the client thread. */
    public static void bubbleReceived(Minecraft client, BeePayloads.Bubble payload) {
        serverConnection = client.getConnection();
        if (!config.enabled || client.level == null || !(client.level.getEntity(payload.entityId()) instanceof Bee bee)) {
            return;
        }
        BeeReply reply = new BeeReply(payload.mood(), payload.high(), payload.text());
        long duration = (long) (config.bubbleDurationSeconds * TimeUnit.SECONDS.toNanos(1));
        BeeBubble bubble = BeeBubble.create(reply, client.font, duration, config.radius * config.radius);
        reactions.put(bee, new ServerReaction(bubble, bee.tickCount, Math.clamp(payload.spinTicks(), 0, 160)));
    }

    private record ServerReaction(BeeBubble bubble, int startAge, int spinTicks) {}
}
