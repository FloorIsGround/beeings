package dev.beeings;

import dev.beeings.compat.Flowers;
import dev.beeings.brain.BeeBrain;
import dev.beeings.brain.BeeReply;
import dev.beeings.mind.BeeEvent;
import dev.beeings.mind.BeeEvent.Kind;
import dev.beeings.mind.BeeMind;
import dev.beeings.network.BeePayloads;
import dev.beeings.platform.BeeingsPlatform;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.bee.Bee;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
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
    private final WeakHashMap<Bee, State> states = new WeakHashMap<>();
    /** Bees swept recently (near some player): the only ones dispatch looks at. */
    private final Set<Bee> active = Collections.newSetFromMap(new IdentityHashMap<>());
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
    /** Players already told this server runs Beeings; weak, so disconnected players drop out. */
    private final Set<ServerPlayer> announced = Collections.newSetFromMap(new WeakHashMap<>());
    private int lastAccrualTick = -1;
    private boolean closed;

    BeeReactions(MinecraftServer server, BeeingsConfig config) {
        this.server = server;
        this.config = config;
        this.brain = config.createBrain();
    }

    void nearby(ServerLevel world, Vec3 origin, Kind kind, LivingEntity actor, Block block) {
        if (!config.enabled) return;
        double radius = config.radius;
        var event = new Observation(describe(kind, actor, block == null ? null : block.getName().getString()),
                actor == null ? null : actor.getUUID(), origin, radius, world.getGameTime());
        AABB area = new AABB(origin, origin).inflate(radius);
        world.getEntitiesOfClass(Bee.class, area, bee -> bee.isAlive()
                        && bee.distanceToSqr(origin) <= radius * radius)
                .stream().sorted(Comparator.comparingDouble(bee -> bee.distanceToSqr(origin)))
                .limit(BEES_PER_EVENT).forEach(bee -> state(bee).remember(event));
    }

    /** Once per world tick. */
    void tick(ServerLevel world) {
        if (!config.enabled || closed) return;
        if (server.getTickCount() != lastAccrualTick) {
            lastAccrualTick = server.getTickCount();
            double rate = config.repliesPerSecond();
            tokens = Math.min(Math.max(1, rate), tokens + rate / 20);
        }
        announce(world);
        List<ServerPlayer> players = world.getPlayers(player -> player.isAlive() && !player.isSpectator());
        long now = world.getGameTime();
        if (players.isEmpty()) {
            active.removeIf(bee -> bee.level() == world);
            return;
        }
        for (ServerPlayer player : players) {
            if (Math.floorMod(now + player.getId(), SWEEP_INTERVAL) == 0) sweep(world, player, now);
        }
        dispatch(world, players, now);
    }

    /** Tells each Beeings client once per connection that this server handles bubbles (see {@link BeePayloads.Hello}).
     *  Retried every tick until the client's channels are known; vanilla clients never qualify. */
    private void announce(ServerLevel world) {
        BeeingsPlatform platform = BeeingsPlatform.get();
        for (ServerPlayer player : world.players()) {
            if (!announced.contains(player) && platform.canSend(player, BeePayloads.Hello.ID)) {
                platform.send(player, new BeePayloads.Hello());
                announced.add(player);
            }
        }
    }

    private State state(Bee bee) {
        return states.computeIfAbsent(bee, ignored -> new State());
    }

    private void sweep(ServerLevel world, ServerPlayer player, long now) {
        double range = config.playerRange;
        AABB area = player.getBoundingBox().inflate(range);
        // Bees a little past the player's range still count as company for bees at the edge.
        List<Bee> bees = world.getEntitiesOfClass(Bee.class, area.inflate(LONELY_RANGE), Bee::isAlive);
        if (bees.isEmpty()) return;
        // Other bees are not "creatures" to a bee: in a farm they are always there, and matching them is what
        // made the old per-bee scan quadratic. Social reactions to other bees use the bee grid instead.
        List<LivingEntity> creatures = world.getEntitiesOfClass(LivingEntity.class, area.inflate(CREATURE_RANGE),
                entity -> !(entity instanceof Bee) && entity.isAlive() && !entity.isSpectator());
        SpatialGrid<Bee> beeGrid = new SpatialGrid<>(CROWD_RANGE, bees);
        SpatialGrid<LivingEntity> creatureGrid = creatures.isEmpty() ? null : new SpatialGrid<>(CREATURE_RANGE, creatures);
        long dayTime = Math.floorMod(world.getDayTime(), 24000L);
        boolean night = !world.dimensionType().hasFixedTime() && dayTime >= 13000 && dayTime < 23000;
        for (Bee bee : bees) {
            if (bee.distanceToSqr(player) > range * range) continue;
            State state = state(bee);
            if (now - state.seen < SWEEP_INTERVAL) continue; // already swept via another player
            state.seen = now;
            active.add(bee);
            observe(world, bee, state, creatureGrid, night, now);
            socialise(bee, state, beeGrid, now);
        }
    }

    private void observe(ServerLevel world, Bee bee, State state, SpatialGrid<LivingEntity> creatures,
                         boolean night, long now) {
        boolean rain = world.isRainingAt(bee.blockPosition());
        Set<UUID> nearby = new HashSet<>();
        if (creatures != null) creatures.forEachNear(bee, CREATURE_RANGE, (actor, distance) -> {
            nearby.add(actor.getUUID());
            if (!state.nearby.contains(actor.getUUID())) state.arrivals.add(actor.getUUID());
            if (actor instanceof Player player && distance <= FLOWER_RANGE * FLOWER_RANGE) {
                ItemStack flower = player.getMainHandItem();
                if (!Flowers.isFlower(flower)) flower = player.getOffhandItem();
                if (Flowers.isFlower(flower)) {
                    state.remember(new Observation(describe(Kind.FLOWER_OFFERED, player, flower.getHoverName().getString()),
                            player.getUUID(), null, FLOWER_RANGE, now));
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
    private void socialise(Bee bee, State state, SpatialGrid<Bee> bees, long now) {
        int[] company = {0};
        Bee[] close = {null};
        bees.forEachNear(bee, CROWD_RANGE, (other, distance) -> {
            company[0]++;
            if (close[0] == null && distance <= MEET_RANGE * MEET_RANGE) close[0] = other;
            return company[0] < CROWD_SIZE;
        });
        boolean crowded = company[0] >= CROWD_SIZE;
        if (state.firstSeen == Long.MIN_VALUE) state.firstSeen = now;
        if (company[0] > 0 || bees.anyNear(bee, LONELY_RANGE, other -> true)) state.lastCompany = now;
        boolean lonely = now - Math.max(state.lastCompany, state.firstSeen) >= LONELY_TICKS;

        Bee other = close[0];
        if (!crowded && other != null && now - state.firstSeen >= SWEEP_INTERVAL
                && !(other.getUUID().equals(state.metWith) && now - state.metAt < MEET_COOLDOWN)) {
            State otherState = state(other);
            if (!(bee.getUUID().equals(otherState.metWith) && now - otherState.metAt < MEET_COOLDOWN)) {
                meet(bee, state, other, now);
                meet(other, otherState, bee, now);
            }
        }
        if (state.arrivals.isEmpty() && state.pending == null && ThreadLocalRandom.current().nextInt(40) == 0) {
            Kind kind = crowded ? Kind.CROWD : lonely ? Kind.LONELY : Kind.IDLE;
            state.remember(new Observation(BeeEvent.of(kind), null, null, config.radius, now));
        }
    }

    private static void meet(Bee bee, State state, Bee other, long now) {
        state.metWith = other.getUUID();
        state.metAt = now;
        state.remember(new Observation(describe(Kind.BEE_MET, other, null), other.getUUID(), null, CREATURE_RANGE, now));
    }

    /** Spend the reply budget on the most deserving bees near players. */
    private void dispatch(ServerLevel world, List<ServerPlayer> players, long now) {
        int slots = Math.min((int) tokens, config.jobLimit() - inFlight);
        if (slots <= 0) return;
        List<Candidate> candidates = new ArrayList<>();
        for (Iterator<Bee> iterator = active.iterator(); iterator.hasNext();) {
            Bee bee = iterator.next();
            State state = states.get(bee);
            if (state == null || bee.isRemoved() || now - state.seen > ACTIVE_TICKS) {
                iterator.remove();
                continue;
            }
            if (bee.level() != world || state.inFlight || now < state.nextAllowed) continue;
            if (state.pending != null && now - state.pending.time > EVENT_LIFETIME) state.pending = null;
            // An angry bee doesn't chatter: only things that happen to it get a (grumpy) answer until it calms down.
            if (bee.isAngry() && (state.pending == null || state.pending.ambient())) continue;
            boolean ambientReady = now >= state.nextAmbient;
            int priority;
            if (state.pending != null && (!state.pending.ambient() || ambientReady)) {
                priority = state.pending.priority();
            } else if (ambientReady && !state.arrivals.isEmpty()) {
                priority = 0;
            } else {
                continue;
            }
            ServerPlayer nearest = null;
            double nearestDistance = Double.MAX_VALUE;
            for (ServerPlayer player : players) {
                double distance = bee.distanceToSqr(player);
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
    private boolean submitPartner(ServerLevel world, Bee bee, Observation observation, long now) {
        if (!(world.getEntity(observation.actor) instanceof Bee partner)) return false;
        State state = states.get(partner);
        if (state == null || state.inFlight || state.pending == null || state.pending.event.kind() != Kind.BEE_MET
                || !bee.getUUID().equals(state.pending.actor)) return false;
        Observation meeting = state.pending;
        state.pending = null;
        if (!valid(world, partner, meeting)) return false;
        tokens -= 1;
        submit(world, partner, state, meeting, now);
        return true;
    }

    private void onScreen(ServerPlayer player, long now, int added) {
        ArrayDeque<Long> screen = screens.computeIfAbsent(player.getUUID(), ignored -> new ArrayDeque<>());
        for (int i = 0; i < added; i++) screen.addLast(now + Math.round(config.bubbleDurationSeconds * 20) + 20);
    }

    private int bubblesAround(ServerPlayer player, long now) {
        ArrayDeque<Long> screen = screens.get(player.getUUID());
        if (screen == null) return 0;
        while (!screen.isEmpty() && screen.peekFirst() <= now) screen.pollFirst();
        if (screen.isEmpty()) screens.remove(player.getUUID());
        return screen.size();
    }

    private static Observation nextArrival(ServerLevel world, Bee bee, State state, long now) {
        for (var iterator = state.arrivals.iterator(); iterator.hasNext();) {
            UUID id = iterator.next();
            iterator.remove();
            if (world.getEntity(id) instanceof LivingEntity actor && loaded(world, actor)
                    && !actor.isSpectator() && bee.distanceToSqr(actor) <= CREATURE_RANGE * CREATURE_RANGE) {
                return new Observation(describe(Kind.CREATURE_NEAR, actor, null), id, null, CREATURE_RANGE, now);
            }
        }
        return null;
    }

    private static BeeEvent describe(Kind kind, LivingEntity actor, String object) {
        String name = actor == null ? null : actor.getName().getString().strip();
        return BeeEvent.byActor(kind, name == null || name.isEmpty() ? null : name,
                actor instanceof Enemy, actor instanceof Player)
                .withObject(object == null || object.isBlank() ? null : object);
    }

    private void submit(ServerLevel world, Bee bee, State state, Observation observation, long now) {
        state.inFlight = true;
        state.lastSpoke = now;
        inFlight++;
        var random = ThreadLocalRandom.current();
        long cooldown = Math.round(config.cooldownSeconds * 20);
        state.nextAllowed = now + cooldown + random.nextLong(cooldown / 4 + 1);
        long ambientCooldown = Math.round(config.ambientCooldownSeconds * 20);
        state.nextAmbient = Math.max(state.nextAmbient, now + ambientCooldown + random.nextLong(ambientCooldown / 2 + 1));
        long seed = bee.getUUID().getMostSignificantBits() ^ bee.getUUID().getLeastSignificantBits();
        double temperament = BeeMind.temperament(seed, config.temperament);
        // A mood caught from a neighbour colours some of this bee's own unprompted remarks (never anger).
        boolean alreadyAngry = bee.isAngry();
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

    private void finish(ServerLevel world, Bee bee, State state, Observation observation, BeeMind.Outcome outcome) {
        state.inFlight = false;
        inFlight--;
        if (closed || outcome == null || world.getGameTime() - observation.time > EVENT_LIFETIME
                || !valid(world, bee, observation)) return;
        // The bee got angry while this reply was being written: a calm or happy line would contradict it.
        if (bee.isAngry() && !"angry".equals(outcome.reply().mood())) return;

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
        BeeingsPlatform platform = BeeingsPlatform.get();
        // Players with the bee's chunk loaded: the same set that can see the bee, without any loader API.
        for (var player : world.getChunkSource().chunkMap.getPlayers(bee.chunkPosition(), false)) {
            if (platform.canSend(player, BeePayloads.Bubble.ID)) platform.send(player, payload);
        }
        spreadMood(world, bee, mood);
    }

    /** Nearby bees remember this bubble's mood for a while; see {@code nudge} in {@link #submit}. */
    private void spreadMood(ServerLevel world, Bee bee, String mood) {
        if (config.moodSpreadChance <= 0 || mood.equals("angry") || mood.equals("neutral")) return;
        long until = world.getGameTime() + ECHO_TICKS;
        world.getEntitiesOfClass(Bee.class, bee.getBoundingBox().inflate(CROWD_RANGE),
                        other -> other != bee && other.isAlive() && other.distanceToSqr(bee) <= CROWD_RANGE * CROWD_RANGE)
                .stream().limit(8).forEach(other -> {
                    State state = state(other);
                    state.echoMood = mood;
                    state.echoUntil = until;
                });
    }

    private static boolean valid(ServerLevel world, Bee bee, Observation observation) {
        if (!loaded(world, bee)) return false;
        double rangeSquared = observation.range * observation.range;
        if (observation.origin != null && bee.distanceToSqr(observation.origin) > rangeSquared) return false;
        return observation.actor == null || world.getEntity(observation.actor) instanceof LivingEntity actor
                && loaded(world, actor) && bee.distanceToSqr(actor) <= rangeSquared;
    }

    static boolean loaded(ServerLevel world, LivingEntity entity) {
        return entity.isAlive() && !entity.isRemoved() && entity.level() == world
                && world.getEntity(entity.getUUID()) == entity && world.isLoaded(entity.blockPosition());
    }

    @Override
    public void close() {
        closed = true;
        worker.shutdownNow();
        states.clear();
        active.clear();
        screens.clear();
    }

    private record Candidate(Bee bee, State state, ServerPlayer player, double score) {}

    private record Observation(BeeEvent event, UUID actor, Vec3 origin, double range, long time) {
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
