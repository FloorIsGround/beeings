package dev.beeings;

import dev.beeings.brain.BeeBrain;
import dev.beeings.brain.BeeReply;
import dev.beeings.mind.BeeEvent;
import dev.beeings.mind.BeeEvent.Kind;
import dev.beeings.mind.BeeMind;
import dev.beeings.network.BeePayloads;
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
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Server-side reaction scheduler.
 *
 * <p>Cost model: bees only think near players. Each player sweeps its surroundings every
 * {@link #SWEEP_INTERVAL} ticks with two typed entity queries (bees, and non-bee creatures), and the
 * bees found are matched against that short creature list. Work grows with players x bees rather than
 * bees x bees, and bees away from every player cost nothing.
 *
 * <p>Pacing: replies share a server-wide budget (token bucket); when more bees want to talk than the
 * budget allows, important events go first, then bees closer to a player, then bees that have been
 * quiet longest. Ambient remarks (idle, weather, passing creatures) have a long per-bee cooldown and
 * a per-player cap on bubbles around them at once.
 */
final class BeeReactions implements AutoCloseable {
    private static final int BEES_PER_EVENT = 4;
    private static final int SWEEP_INTERVAL = 10;
    private static final int ACTIVE_TICKS = 2 * SWEEP_INTERVAL;
    private static final int EVENT_LIFETIME = 180;
    private static final double CREATURE_RANGE = 6;
    private static final double FLOWER_RANGE = 5;
    private static final double CROWD_RANGE = 4;
    private static final int CROWD_SIZE = 4;
    private static final double MEET_RANGE = 2;
    private static final int MEET_COOLDOWN = 1200;
    private static final double LONELY_RANGE = 8;
    private static final int LONELY_TICKS = 400;
    private static final int ECHO_TICKS = 600;

    private final MinecraftServer server;
    private final BeeingsConfig config;
    private final WeakHashMap<BeeEntity, State> states = new WeakHashMap<>();
    /** Bees swept recently (near some player): the only ones dispatch looks at. */
    private final Set<BeeEntity> active = Collections.newSetFromMap(new IdentityHashMap<>());
    /** Per player: ticks at which the bubbles recently started around them expire. */
    private final Map<UUID, ArrayDeque<Long>> screens = new HashMap<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Beeings server brain");
        thread.setDaemon(true);
        return thread;
    });
    BeeBrain brain;
    private int inFlight;
    private double tokens = 1;
    private int lastAccrualTick = -1;
    private boolean closed;

    BeeReactions(MinecraftServer server, BeeingsConfig config) {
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

    /** Once per world tick. */
    void tick(ServerWorld world) {
        if (!config.enabled || closed) return;
        if (server.getTicks() != lastAccrualTick) {
            lastAccrualTick = server.getTicks();
            double rate = config.repliesPerSecond();
            tokens = Math.min(Math.max(1, rate), tokens + rate / 20);
        }
        List<ServerPlayerEntity> players = world.getPlayers(player -> player.isAlive() && !player.isSpectator());
        long now = world.getTime();
        if (players.isEmpty()) {
            active.removeIf(bee -> bee.getEntityWorld() == world);
            return;
        }
        for (ServerPlayerEntity player : players) {
            if (Math.floorMod(now + player.getId(), SWEEP_INTERVAL) == 0) sweep(world, player, now);
        }
        dispatch(world, players, now);
    }

    private State state(BeeEntity bee) {
        return states.computeIfAbsent(bee, ignored -> new State());
    }

    private void sweep(ServerWorld world, ServerPlayerEntity player, long now) {
        double range = config.playerRange;
        Box area = player.getBoundingBox().expand(range);
        // Bees a little past the player's range still count as company for bees at the edge.
        List<BeeEntity> bees = world.getEntitiesByClass(BeeEntity.class, area.expand(LONELY_RANGE), BeeEntity::isAlive);
        if (bees.isEmpty()) return;
        // Other bees are not "creatures" to a bee: in a farm they are always there, and matching them is what
        // made the old per-bee scan quadratic. Social reactions to other bees use the bee grid instead.
        List<LivingEntity> creatures = world.getEntitiesByClass(LivingEntity.class, area.expand(CREATURE_RANGE),
                entity -> !(entity instanceof BeeEntity) && entity.isAlive() && !entity.isSpectator());
        SpatialGrid<BeeEntity> beeGrid = new SpatialGrid<>(CROWD_RANGE, bees);
        SpatialGrid<LivingEntity> creatureGrid = creatures.isEmpty() ? null : new SpatialGrid<>(CREATURE_RANGE, creatures);
        long dayTime = Math.floorMod(world.getTimeOfDay(), 24000L);
        boolean night = !world.getDimension().hasFixedTime() && dayTime >= 13000 && dayTime < 23000;
        for (BeeEntity bee : bees) {
            if (bee.squaredDistanceTo(player) > range * range) continue;
            State state = state(bee);
            if (now - state.seen < SWEEP_INTERVAL) continue; // already swept via another player
            state.seen = now;
            active.add(bee);
            observe(world, bee, state, creatureGrid, night, now);
            socialise(bee, state, beeGrid, now);
        }
    }

    private void observe(ServerWorld world, BeeEntity bee, State state, SpatialGrid<LivingEntity> creatures,
                         boolean night, long now) {
        boolean rain = world.hasRain(bee.getBlockPos());
        Set<UUID> nearby = new HashSet<>();
        if (creatures != null) creatures.forEachNear(bee, CREATURE_RANGE, (actor, distance) -> {
            nearby.add(actor.getUuid());
            if (!state.nearby.contains(actor.getUuid())) state.arrivals.add(actor.getUuid());
            if (actor instanceof PlayerEntity player && distance <= FLOWER_RANGE * FLOWER_RANGE) {
                ItemStack flower = player.getMainHandStack();
                if (!flower.isIn(ItemTags.FLOWERS)) flower = player.getOffHandStack();
                if (flower.isIn(ItemTags.FLOWERS)) {
                    state.remember(new Observation(describe(Kind.FLOWER_OFFERED, player, flower.getName().getString()),
                            player.getUuid(), null, FLOWER_RANGE, now));
                }
            }
            return true;
        });
        state.nearby = nearby.isEmpty() ? Set.of() : nearby;
        if (!state.arrivals.isEmpty()) state.arrivals.retainAll(nearby);

        // Rising edges only; the single pending slot keeps the higher-priority (or first) of the two.
        if (rain && !state.rain) state.remember(new Observation(BeeEvent.of(Kind.RAIN), null, null, config.radius, now));
        if (night && !state.night) state.remember(new Observation(BeeEvent.of(Kind.NIGHT), null, null, config.radius, now));
        state.rain = rain;
        state.night = night;
    }

    /**
     * Group feelings, from the bee grid with early exits (a packed farm stops after a few neighbours):
     * idle remarks become crowd (content) or lonely (sad) remarks, and two bees that newly meet outside a crowd
     * both get a meeting event about each other.
     */
    private void socialise(BeeEntity bee, State state, SpatialGrid<BeeEntity> bees, long now) {
        int[] company = {0};
        BeeEntity[] close = {null};
        bees.forEachNear(bee, CROWD_RANGE, (other, distance) -> {
            company[0]++;
            if (close[0] == null && distance <= MEET_RANGE * MEET_RANGE) close[0] = other;
            return company[0] < CROWD_SIZE;
        });
        boolean crowded = company[0] >= CROWD_SIZE;
        if (state.firstSeen == Long.MIN_VALUE) state.firstSeen = now;
        if (company[0] > 0 || bees.anyNear(bee, LONELY_RANGE, other -> true)) state.lastCompany = now;
        boolean lonely = now - Math.max(state.lastCompany, state.firstSeen) >= LONELY_TICKS;

        BeeEntity other = close[0];
        if (!crowded && other != null && now - state.firstSeen >= SWEEP_INTERVAL
                && !(other.getUuid().equals(state.metWith) && now - state.metAt < MEET_COOLDOWN)) {
            State otherState = state(other);
            if (!(bee.getUuid().equals(otherState.metWith) && now - otherState.metAt < MEET_COOLDOWN)) {
                meet(bee, state, other, now);
                meet(other, otherState, bee, now);
            }
        }
        if (state.arrivals.isEmpty() && state.pending == null && ThreadLocalRandom.current().nextInt(40) == 0) {
            Kind kind = crowded ? Kind.CROWD : lonely ? Kind.LONELY : Kind.IDLE;
            state.remember(new Observation(BeeEvent.of(kind), null, null, config.radius, now));
        }
    }

    private static void meet(BeeEntity bee, State state, BeeEntity other, long now) {
        state.metWith = other.getUuid();
        state.metAt = now;
        state.remember(new Observation(describe(Kind.BEE_MET, other, null), other.getUuid(), null, CREATURE_RANGE, now));
    }

    /** Spend the reply budget on the most deserving bees near players. */
    private void dispatch(ServerWorld world, List<ServerPlayerEntity> players, long now) {
        int slots = Math.min((int) tokens, config.jobLimit() - inFlight);
        if (slots <= 0) return;
        List<Candidate> candidates = new ArrayList<>();
        for (Iterator<BeeEntity> iterator = active.iterator(); iterator.hasNext();) {
            BeeEntity bee = iterator.next();
            State state = states.get(bee);
            if (state == null || bee.isRemoved() || now - state.seen > ACTIVE_TICKS) {
                iterator.remove();
                continue;
            }
            if (bee.getEntityWorld() != world || state.inFlight || now < state.nextAllowed) continue;
            if (state.pending != null && now - state.pending.time > EVENT_LIFETIME) state.pending = null;
            // An angry bee doesn't chatter: only things that happen to it get a (grumpy) answer until it calms down.
            if (bee.hasAngerTime() && (state.pending == null || state.pending.ambient())) continue;
            boolean ambientReady = now >= state.nextAmbient;
            int priority;
            if (state.pending != null && (!state.pending.ambient() || ambientReady)) {
                priority = state.pending.priority();
            } else if (ambientReady && !state.arrivals.isEmpty()) {
                priority = 0;
            } else {
                continue;
            }
            ServerPlayerEntity nearest = null;
            double nearestDistance = Double.MAX_VALUE;
            for (ServerPlayerEntity player : players) {
                double distance = bee.squaredDistanceTo(player);
                if (distance < nearestDistance) {
                    nearest = player;
                    nearestDistance = distance;
                }
            }
            if (nearest == null) continue;
            // Big events (hurt, hive broken, honey taken) always get their bubble; everything else respects
            // how many bubbles are already around the player.
            if (priority < 3 && bubblesAround(nearest, now) >= config.maxBubblesPerPlayer) continue;
            double quietSeconds = Math.min(60, (now - state.lastSpoke) / 20.0);
            double score = priority * 1000 - Math.sqrt(nearestDistance) + quietSeconds * 0.25;
            candidates.add(new Candidate(bee, state, nearest, score));
        }
        candidates.sort(Comparator.comparingDouble(Candidate::score).reversed());
        for (Candidate candidate : candidates) {
            if (slots <= 0) break;
            State state = candidate.state;
            Observation observation = null;
            if (state.pending != null && (!state.pending.ambient() || now >= state.nextAmbient)) {
                observation = state.pending;
                state.pending = null;
                if (!valid(world, candidate.bee, observation)) observation = null;
            }
            if (observation == null && now >= state.nextAmbient) {
                observation = nextArrival(world, candidate.bee, state, now);
            }
            if (observation == null) continue;
            slots--;
            tokens -= 1;
            submit(world, candidate.bee, state, observation, now);
            onScreen(candidate.player, now, 1);
            if (observation.event.kind() == Kind.BEE_MET && submitPartner(world, candidate.bee, observation, now)) {
                onScreen(candidate.player, now, 1);
            }
        }
    }

    /** Two bees that met answer together: the other one goes out with the first, even if it costs one extra slot. */
    private boolean submitPartner(ServerWorld world, BeeEntity bee, Observation observation, long now) {
        if (!(world.getEntity(observation.actor) instanceof BeeEntity partner)) return false;
        State state = states.get(partner);
        if (state == null || state.inFlight || state.pending == null || state.pending.event.kind() != Kind.BEE_MET
                || !bee.getUuid().equals(state.pending.actor)) return false;
        Observation meeting = state.pending;
        state.pending = null;
        if (!valid(world, partner, meeting)) return false;
        tokens -= 1;
        submit(world, partner, state, meeting, now);
        return true;
    }

    private void onScreen(ServerPlayerEntity player, long now, int added) {
        ArrayDeque<Long> screen = screens.computeIfAbsent(player.getUuid(), ignored -> new ArrayDeque<>());
        for (int i = 0; i < added; i++) screen.addLast(now + Math.round(config.bubbleDurationSeconds * 20) + 20);
    }

    private int bubblesAround(ServerPlayerEntity player, long now) {
        ArrayDeque<Long> screen = screens.get(player.getUuid());
        if (screen == null) return 0;
        while (!screen.isEmpty() && screen.peekFirst() <= now) screen.pollFirst();
        if (screen.isEmpty()) screens.remove(player.getUuid());
        return screen.size();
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
        state.lastSpoke = now;
        inFlight++;
        var random = ThreadLocalRandom.current();
        long cooldown = Math.round(config.cooldownSeconds * 20);
        state.nextAllowed = now + cooldown + random.nextLong(cooldown / 4 + 1);
        long ambientCooldown = Math.round(config.ambientCooldownSeconds * 20);
        state.nextAmbient = Math.max(state.nextAmbient, now + ambientCooldown + random.nextLong(ambientCooldown / 2 + 1));
        long seed = bee.getUuid().getMostSignificantBits() ^ bee.getUuid().getLeastSignificantBits();
        double temperament = BeeMind.temperament(seed, config.temperament);
        // A mood caught from a neighbour colours some of this bee's own unprompted remarks (never anger).
        boolean alreadyAngry = bee.hasAngerTime();
        String nudge = observation.ambient() && now < state.echoUntil
                && random.nextDouble() < config.moodSpreadChance ? state.echoMood : null;
        BeeBrain requestBrain = brain;

        worker.execute(() -> {
            BeeMind.Outcome outcome = null;
            try {
                BeeMind.Plan plan = BeeMind.plan(observation.event, temperament, ThreadLocalRandom.current(), nudge,
                        alreadyAngry);
                outcome = BeeMind.resolve(plan, requestBrain.respond(plan.prompt(), plan.prefill()));
            } catch (RuntimeException e) {
                BeeingsServer.LOGGER.warn("Beeings could not generate a reply", e);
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
        // The bee got angry while this reply was being written: a calm or happy line would contradict it.
        if (bee.hasAngerTime() && !"angry".equals(outcome.reply().mood())) return;

        LivingEntity actor = observation.actor == null ? null : (LivingEntity) world.getEntity(observation.actor);
        // HARD events are the ones vanilla already angers bees for (revenge, hive break, unsmoked harvest).
        // Leave that anger entirely to vanilla: owning it would cut vanilla's 20-39 s anger down to ours.
        boolean vanillaOwnsAnger = observation.event.kind().tier == BeeEvent.Tier.HARD
                && outcome.behaviour() == BeeMind.Behaviour.ANGER_AT_ACTOR;
        int spinTicks = config.behaviours && !vanillaOwnsAnger ? ((BeeDirectiveGoal.Holder) bee).beeings$goal()
                .apply(world, actor, observation.range, outcome) : 0;
        BeeReply reply = outcome.reply();
        if (reply.text().isEmpty() && spinTicks == 0) return;
        String mood = reply.mood().length() <= 60 ? reply.mood() : "neutral";
        var payload = new BeePayloads.Bubble(bee.getId(), mood, reply.high(), reply.text(), spinTicks);
        for (var player : PlayerLookup.tracking(bee)) {
            if (ServerPlayNetworking.canSend(player, BeePayloads.Bubble.ID)) ServerPlayNetworking.send(player, payload);
        }
        spreadMood(world, bee, mood);
    }

    /** Nearby bees remember this bubble's mood for a while; see {@code nudge} in {@link #submit}. */
    private void spreadMood(ServerWorld world, BeeEntity bee, String mood) {
        if (config.moodSpreadChance <= 0 || mood.equals("angry") || mood.equals("neutral")) return;
        long until = world.getTime() + ECHO_TICKS;
        world.getEntitiesByClass(BeeEntity.class, bee.getBoundingBox().expand(CROWD_RANGE),
                        other -> other != bee && other.isAlive() && other.squaredDistanceTo(bee) <= CROWD_RANGE * CROWD_RANGE)
                .stream().limit(8).forEach(other -> {
                    State state = state(other);
                    state.echoMood = mood;
                    state.echoUntil = until;
                });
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
        active.clear();
        screens.clear();
    }

    private record Candidate(BeeEntity bee, State state, ServerPlayerEntity player, double score) {}

    private record Observation(BeeEvent event, UUID actor, Vec3d origin, double range, long time) {
        int priority() {
            return switch (event.kind()) {
                case HURT, HIVE_BROKEN, HONEY_TAKEN -> 3;
                case FLOWER_PLACED, HIVE_PLACED, FLOWER_BROKEN, HONEY_TAKEN_SMOKED -> 2;
                case FLOWER_OFFERED, RAIN, NIGHT, BEE_MET -> 1;
                default -> 0;
            };
        }

        /** Remarks nobody directly caused: these wait for the long ambient cooldown. */
        boolean ambient() {
            return event.kind().tier == BeeEvent.Tier.NONE;
        }
    }

    private static final class State {
        long nextAllowed;
        long nextAmbient;
        long lastSpoke = Long.MIN_VALUE / 2;
        long seen = Long.MIN_VALUE / 2;
        long firstSeen = Long.MIN_VALUE;
        long lastCompany = Long.MIN_VALUE;
        UUID metWith;
        long metAt;
        String echoMood;
        long echoUntil;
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
