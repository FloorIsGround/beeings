package dev.beeings;

import dev.beeings.brain.BeeBrain;
import dev.beeings.brain.BeeReply;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.passive.BeeEntity;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

final class BeeScheduler {
    private final BeeingsConfig config;
    private final double radiusSquared;
    private final long cooldown;
    private final long bubbleDuration;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Beeings brain");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<BeeEntity, BeeState> bees = new IdentityHashMap<>();
    private final long ambientCooldown;
    private ClientWorld world;
    private int inFlight;
    private double tokens = 1;

    BeeScheduler(BeeingsConfig config) {
        this.config = config;
        radiusSquared = config.radius * config.radius;
        cooldown = secondsToNanos(config.cooldownSeconds);
        bubbleDuration = secondsToNanos(config.bubbleDurationSeconds);
        ambientCooldown = secondsToNanos(config.ambientCooldownSeconds);
    }

    void tick(MinecraftClient client) {
        if (BeeingsClient.serverAuthoritative()) {
            clearBees();
            world = null;
            return;
        }
        ClientWorld nextWorld = client.world;
        ClientPlayerEntity player = client.player;
        if (nextWorld != world || player == null) {
            clearBees();
            world = nextWorld;
        }
        if (nextWorld == null || player == null || client.isPaused()) {
            return;
        }

        long now = System.nanoTime();
        bees.entrySet().removeIf(entry -> {
            BeeEntity bee = entry.getKey();
            BeeState state = entry.getValue();
            if (!loaded(nextWorld, bee)) {
                state.cancel();
                return true;
            }
            if (bee.squaredDistanceTo(player) > radiusSquared) {
                state.cancel();
                return now - state.nextAllowed >= 0;
            }
            if (state.bubble != null && state.bubble.expired(now)) {
                state.bubble = null;
            }
            return false;
        });

        // Same pacing as the server: a reply budget, a cap on bubbles around the player, nearest bees first,
        // a long cooldown for unprompted remarks, and no chatter from angry bees.
        double rate = config.repliesPerSecond();
        tokens = Math.min(Math.max(1, rate), tokens + rate / 20);
        var nearby = nextWorld.getEntitiesByClass(BeeEntity.class,
                player.getBoundingBox().expand(config.radius),
                entity -> entity.isAlive() && !entity.isInvisible()
                        && entity.squaredDistanceTo(player) <= radiusSquared);
        for (BeeEntity bee : nearby) {
            bees.computeIfAbsent(bee, ignored -> new BeeState(now, ambientCooldown)).observations.update(bee, nextWorld, now);
        }
        nearby.sort(java.util.Comparator.comparingDouble(bee -> bee.squaredDistanceTo(player)));
        int around = inFlight;
        for (BeeState state : bees.values()) {
            if (state.bubble != null) around++;
        }
        for (BeeEntity bee : nearby) {
            if (tokens < 1 || inFlight >= config.jobLimit()) break;
            BeeState state = bees.get(bee);
            if (state.request != null || state.bubble != null || now - state.nextAllowed < 0) {
                continue;
            }
            boolean allowCalm = around < config.maxBubblesPerPlayer;
            boolean allowAmbient = allowCalm && !bee.hasAngerTime() && now - state.nextAmbient >= 0;
            String prompt = state.observations.choose(bee, player, nextWorld, allowCalm, allowAmbient);
            if (prompt != null) {
                tokens -= 1;
                around++;
                schedule(client, nextWorld, bee, state, prompt, now);
            }
        }
    }

    BeeBubble bubbleFor(BeeEntity bee) {
        BeeState state = bees.get(bee);
        if (state == null || state.bubble == null || !bee.isAlive() || bee.isInvisible()
                || state.bubble.expired(System.nanoTime())) {
            return null;
        }
        return state.bubble;
    }

    private void schedule(MinecraftClient client, ClientWorld source, BeeEntity bee, BeeState state,
                          String prompt, long now) {
        BeeBrain brain = BeeingsClient.brain();
        // Same rule as the server: an angry bee's reply starts as anger, whatever the prompt.
        String prefill = bee.hasAngerTime() ? "[angry:" : null;
        Request request = new Request();
        state.request = request;
        long jitter = ThreadLocalRandom.current().nextLong(cooldown / 4 + 1);
        state.nextAllowed = now + cooldown + jitter;
        state.nextAmbient = now + ambientCooldown + ThreadLocalRandom.current().nextLong(ambientCooldown / 2 + 1);
        inFlight++;

        worker.execute(() -> {
            BeeReply reply = null;
            try {
                if (!request.cancelled) {
                    reply = BeeReply.parse(brain.respond(prompt, prefill));
                }
            } catch (RuntimeException e) {
                BeeingsServer.LOGGER.warn("Beeings brain failed for a prompt", e);
            } finally {
                BeeReply completed = reply;
                client.execute(() -> finish(client, source, bee, state, request, completed));
            }
        });
    }

    private void finish(MinecraftClient client, ClientWorld source, BeeEntity bee, BeeState state,
                        Request request, BeeReply reply) {
        inFlight--;
        if (state.request == request) {
            state.request = null;
        }
        if (request.cancelled || reply == null || reply.text().isEmpty()
                || client.world != source || bees.get(bee) != state || !loaded(source, bee)
                || bee.isInvisible() || client.player == null || bee.squaredDistanceTo(client.player) > radiusSquared
                || bee.hasAngerTime() && !"angry".equals(reply.mood())) {
            return;
        }
        state.bubble = BeeBubble.create(reply, client.textRenderer, bubbleDuration, radiusSquared);
    }

    void close() {
        clearBees();
        worker.shutdownNow();
    }

    private void clearBees() {
        bees.values().forEach(BeeState::cancel);
        bees.clear();
    }

    private static boolean loaded(ClientWorld world, BeeEntity bee) {
        return bee.isAlive() && !bee.isRemoved() && world.getEntityById(bee.getId()) == bee;
    }

    private static long secondsToNanos(double seconds) {
        return (long) (seconds * TimeUnit.SECONDS.toNanos(1));
    }

    private static final class BeeState {
        final BeePrompts.Observations observations = new BeePrompts.Observations();
        long nextAllowed;
        long nextAmbient;
        Request request;
        BeeBubble bubble;

        BeeState(long now, long ambientCooldown) {
            nextAllowed = now;
            // Spread first remarks over the cooldown, so arriving among many bees doesn't set them all off at once.
            nextAmbient = now + ThreadLocalRandom.current().nextLong(ambientCooldown + 1);
        }

        void cancel() {
            if (request != null) {
                request.cancelled = true;
                request = null;
            }
            bubble = null;
        }
    }

    private static final class Request {
        volatile boolean cancelled;
    }
}
