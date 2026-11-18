package dev.beechat;

import dev.beechat.brain.BeeBrain;
import dev.beechat.brain.BeeReply;
import dev.beechat.mind.BeeEvent;
import dev.beechat.mind.BeeEvent.Kind;
import dev.beechat.mind.BeeMind;
import dev.beechat.network.BeePayloads;
import net.fabricmc.fabric.api.networking.v1.PlayerLookup;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.Block;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.passive.BeeEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;

final class BeeReactions implements AutoCloseable {
    private static final int BEES_PER_EVENT = 4;
    private static final int OBSERVATION_INTERVAL = 10;
    private static final int EVENT_LIFETIME = 180;
    private static final double CREATURE_RANGE = 6;
    private static final double FLOWER_RANGE = 5;

    private final MinecraftServer server;
    private final BeeChatConfig config;
    private final WeakHashMap<BeeEntity, State> states = new WeakHashMap<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "BeeChat server brain");
        thread.setDaemon(true);
        return thread;
    });
    BeeBrain brain;
    private int inFlight;
    private boolean closed;

    BeeReactions(MinecraftServer server, BeeChatConfig config) {
        this.server = server;
        this.config = config;
        this.brain = config.createBrain();
    }

    void nearby(ServerWorld world, Vec3d origin, Kind kind, LivingEntity actor, Block block) {
        if (!config.enabled) return;
        double radius = config.radius;
        var event = new Observation(describe(kind, actor, block == null ? null : block.getName().getString()),
                actor == null ? null : actor.getUuid(), origin, radius, world.getTime());
        Box area = new Box(origin, origin).expand(radius);
        world.getEntitiesByClass(BeeEntity.class, area, bee -> bee.isAlive()
                        && bee.squaredDistanceTo(origin) <= radius * radius)
                .stream().sorted(Comparator.comparingDouble(bee -> bee.squaredDistanceTo(origin)))
                .limit(BEES_PER_EVENT).forEach(bee -> state(bee).remember(event));
    }

    void tick(ServerWorld world, BeeEntity bee) {
        if (!config.enabled || !bee.isAlive()) return;
        State state = state(bee);
        long now = world.getTime();
        if (Math.floorMod(bee.age + bee.getId(), OBSERVATION_INTERVAL) == 0) {
            observe(world, bee, state, now);
        }
        if (state.pending != null && now - state.pending.time > EVENT_LIFETIME) state.pending = null;
        if (state.inFlight || inFlight >= config.jobLimit() || now < state.nextAllowed) return;

        Observation observation = state.pending;
        state.pending = null;
        if (observation != null && !valid(world, bee, observation)) observation = null;
        if (observation == null) observation = nextArrival(world, bee, state, now);
        if (observation != null) submit(world, bee, state, observation, now);
    }

    private State state(BeeEntity bee) {
        return states.computeIfAbsent(bee, ignored -> new State());
    }

    private void observe(ServerWorld world, BeeEntity bee, State state, long now) {
        boolean rain = world.hasRain(bee.getBlockPos());
        long dayTime = Math.floorMod(world.getTimeOfDay(), 24000L);
        boolean night = !world.getDimension().hasFixedTime() && dayTime >= 13000 && dayTime < 23000;
        Set<UUID> nearby = new HashSet<>();
        for (LivingEntity actor : world.getEntitiesByClass(LivingEntity.class,
                bee.getBoundingBox().expand(CREATURE_RANGE),
                entity -> entity != bee && entity.isAlive() && !entity.isSpectator()
                        && bee.squaredDistanceTo(entity) <= CREATURE_RANGE * CREATURE_RANGE)) {
            nearby.add(actor.getUuid());
            if (!state.nearby.contains(actor.getUuid())) state.arrivals.add(actor.getUuid());
            if (actor instanceof PlayerEntity player && bee.squaredDistanceTo(player) <= FLOWER_RANGE * FLOWER_RANGE) {
                ItemStack flower = player.getMainHandStack();
                if (!flower.isIn(ItemTags.FLOWERS)) flower = player.getOffHandStack();
                if (flower.isIn(ItemTags.FLOWERS)) {
                    state.remember(new Observation(describe(Kind.FLOWER_OFFERED, player, flower.getName().getString()),
                            player.getUuid(), null, FLOWER_RANGE, now));
                }
            }
        }
        state.nearby = nearby;
        state.arrivals.retainAll(nearby);

        Kind ambient = null;
        if (rain && !state.rain) {
            ambient = Kind.RAIN;
        } else if (night && !state.night) {
            ambient = Kind.NIGHT;
        } else if (state.arrivals.isEmpty() && ThreadLocalRandom.current().nextInt(40) == 0) {
            ambient = Kind.IDLE;
        }
        state.rain = rain;
        state.night = night;
        if (ambient != null) {
            state.remember(new Observation(BeeEvent.of(ambient), null, null, config.radius, now));
        }
    }

    private static Observation nextArrival(ServerWorld world, BeeEntity bee, State state, long now) {
        for (var iterator = state.arrivals.iterator(); iterator.hasNext();) {
            UUID id = iterator.next();
            iterator.remove();
            if (world.getEntity(id) instanceof LivingEntity actor && loaded(world, actor)
                    && !actor.isSpectator() && bee.squaredDistanceTo(actor) <= CREATURE_RANGE * CREATURE_RANGE) {
                return new Observation(describe(Kind.CREATURE_NEAR, actor, null), id, null, CREATURE_RANGE, now);
            }
        }
        return null;
    }

    private static BeeEvent describe(Kind kind, LivingEntity actor, String object) {
        String name = actor == null ? null : actor.getName().getString().strip();
        return BeeEvent.byActor(kind, name == null || name.isEmpty() ? null : name,
                actor instanceof Monster, actor instanceof PlayerEntity)
                .withObject(object == null || object.isBlank() ? null : object);
    }

    private void submit(ServerWorld world, BeeEntity bee, State state, Observation observation, long now) {
        state.inFlight = true;
        inFlight++;
        long cooldown = Math.round(config.cooldownSeconds * 20);
        state.nextAllowed = now + cooldown + ThreadLocalRandom.current().nextLong(cooldown / 4 + 1);
        long seed = bee.getUuid().getMostSignificantBits() ^ bee.getUuid().getLeastSignificantBits();
        double temperament = BeeMind.temperament(seed, config.temperament);
        BeeBrain requestBrain = brain;

        worker.execute(() -> {
            BeeMind.Outcome outcome = null;
            try {
                BeeMind.Plan plan = BeeMind.plan(observation.event, temperament, ThreadLocalRandom.current());
                outcome = BeeMind.resolve(plan, requestBrain.respond(plan.prompt(), plan.prefill()));
            } catch (RuntimeException e) {
                BeeChatServer.LOGGER.warn("BeeChat could not generate a reply", e);
            } finally {
                BeeMind.Outcome result = outcome;
                server.execute(() -> finish(world, bee, state, observation, result));
            }
        });
    }

    private void finish(ServerWorld world, BeeEntity bee, State state, Observation observation, BeeMind.Outcome outcome) {
        state.inFlight = false;
        inFlight--;
        if (closed || outcome == null || world.getTime() - observation.time > EVENT_LIFETIME
                || !valid(world, bee, observation)) return;

        LivingEntity actor = observation.actor == null ? null : (LivingEntity) world.getEntity(observation.actor);
        // HARD events are the ones vanilla already angers bees for (revenge, hive break, unsmoked harvest).
        // Leave that anger entirely to vanilla: owning it would cut vanilla's 20-39 s anger down to ours.
        boolean vanillaOwnsAnger = observation.event.kind().tier == BeeEvent.Tier.HARD
                && outcome.behaviour() == BeeMind.Behaviour.ANGER_AT_ACTOR;
        int spinTicks = config.behaviours && !vanillaOwnsAnger ? ((BeeDirectiveGoal.Holder) bee).beechat$goal()
                .apply(world, actor, observation.range, outcome) : 0;
        BeeReply reply = outcome.reply();
        if (reply.text().isEmpty() && spinTicks == 0) return;
        String mood = reply.mood().length() <= 60 ? reply.mood() : "neutral";
        var payload = new BeePayloads.Bubble(bee.getId(), mood, reply.high(), reply.text(), spinTicks);
        for (var player : PlayerLookup.tracking(bee)) {
            if (ServerPlayNetworking.canSend(player, BeePayloads.Bubble.ID)) ServerPlayNetworking.send(player, payload);
        }
    }

    private static boolean valid(ServerWorld world, BeeEntity bee, Observation observation) {
        if (!loaded(world, bee)) return false;
        double rangeSquared = observation.range * observation.range;
        if (observation.origin != null && bee.squaredDistanceTo(observation.origin) > rangeSquared) return false;
        return observation.actor == null || world.getEntity(observation.actor) instanceof LivingEntity actor
                && loaded(world, actor) && bee.squaredDistanceTo(actor) <= rangeSquared;
    }

    static boolean loaded(ServerWorld world, LivingEntity entity) {
        return entity.isAlive() && !entity.isRemoved() && entity.getEntityWorld() == world
                && world.getEntity(entity.getUuid()) == entity && world.isPosLoaded(entity.getBlockPos());
    }

    @Override
    public void close() {
        closed = true;
        worker.shutdownNow();
        states.clear();
    }

    private record Observation(BeeEvent event, UUID actor, Vec3d origin, double range, long time) {
        int priority() {
            return switch (event.kind()) {
                case HURT, HIVE_BROKEN, HONEY_TAKEN -> 3;
                case FLOWER_PLACED, HIVE_PLACED, FLOWER_BROKEN, HONEY_TAKEN_SMOKED -> 2;
                case FLOWER_OFFERED, RAIN, NIGHT -> 1;
                default -> 0;
            };
        }
    }

    private static final class State {
        long nextAllowed;
        boolean inFlight;
        boolean rain;
        boolean night;
        Set<UUID> nearby = Set.of();
        final Set<UUID> arrivals = new LinkedHashSet<>();
        Observation pending;

        void remember(Observation observation) {
            if (pending == null || observation.time - pending.time > EVENT_LIFETIME
                    || observation.priority() > pending.priority()
                    || observation.event.kind() == pending.event.kind()) {
                pending = observation;
            }
        }
    }
}
