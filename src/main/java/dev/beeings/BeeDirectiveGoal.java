package dev.beeings;

import dev.beeings.mind.ActionLexicon;
import dev.beeings.mind.BeeMind.Behaviour;
import dev.beeings.mind.BeeMind.Outcome;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.util.HoverRandomPos;
import net.minecraft.world.entity.animal.bee.Bee;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.Vec3;

public final class BeeDirectiveGoal extends Goal {
    public interface Holder {
        BeeDirectiveGoal beeings$goal();
    }

    private static final int DURATION = 100;
    private static final int SPIN_TICKS = 60;
    private static final int BLOCK_RANGE = 8;
    private final Bee bee;
    private Directive directive;
    private Directive running;
    private long nextPath;

    public BeeDirectiveGoal(Bee bee) {
        this.bee = bee;
        setFlags(EnumSet.of(Flag.MOVE, Flag.LOOK));
    }

    int apply(ServerLevel world, LivingEntity actor, double range, Outcome outcome) {
        Behaviour behaviour = outcome.behaviour();
        BlockPos block = null;
        Vec3 point = null;
        if (behaviour == Behaviour.GO_TO_BLOCK) {
            block = findBlock(world, outcome.blockTarget());
            if (block == null) behaviour = outcome.fallback();
        }
        switch (behaviour) {
            case NONE -> { return 0; }
            case ANGER_AT_ACTOR -> {
                // An already-angry bee keeps its current anger: a late reply about another creature must not
                // retarget (and shorten) vanilla revenge or hive defence.
                if (actor == null || bee.isAngry() || bee.hasStung() || !bee.canAttack(actor) || actor.isSpectator()
                        || actor instanceof Player player && player.isCreative()) return 0;
            }
            case FOLLOW_ACTOR, HOVER_NEAR_ACTOR -> {
                if (actor == null || bee.isAngry()) return 0;
            }
            case GO_HOME -> {
                block = bee.getHivePos();
                if (!isHive(world, block) || bee.isAngry()) return 0;
            }
            case WANDER -> {
                if (bee.isAngry()) return 0;
                double angle = bee.getRandom().nextDouble() * 2 * Math.PI;
                point = HoverRandomPos.getPos(bee, 5, 3, Math.cos(angle), Math.sin(angle), (float) (Math.PI / 2), 2, 1);
                if (point == null) return 0;
            }
            case GO_TO_BLOCK -> {
                if (bee.isAngry()) return 0;
            }
            case SPIN -> {
                if (bee.isAngry()) return 0;
            }
        }

        int duration = behaviour == Behaviour.SPIN ? SPIN_TICKS : DURATION;
        directive = new Directive(behaviour, actor == null ? null : actor.getUUID(), range * range,
                block, point, world.getGameTime() + duration);
        if (behaviour == Behaviour.ANGER_AT_ACTOR) {
            bee.setTarget(actor);
            bee.setPersistentAngerTarget(EntityReference.of(actor));
            bee.setTimeToRemainAngry(duration);
        }
        return behaviour == Behaviour.SPIN ? SPIN_TICKS : 0;
    }

    public boolean ownsAnger() {
        LivingEntity target = bee.getTarget();
        return directive != null && directive.behaviour == Behaviour.ANGER_AT_ACTOR
                && bee.getPersistentAngerTarget() != null && directive.actor.equals(bee.getPersistentAngerTarget().getUUID())
                && (target == null || directive.actor.equals(target.getUUID()));
    }

    public void expireAnger(ServerLevel world) {
        Directive current = directive;
        if (current == null || current.behaviour != Behaviour.ANGER_AT_ACTOR) return;
        if (!ownsAnger()) {
            directive = null;
        } else {
            LivingEntity actor = current.actorInRange(world, bee);
            if (world.getGameTime() >= current.until || actor == null || !bee.canAttack(actor)
                    || actor instanceof Player player && player.isCreative()) {
                bee.stopBeingAngry();
                directive = null;
            }
        }
    }

    @Override
    public boolean canUse() {
        return directive != null && canMove(directive);
    }

    @Override
    public boolean canContinueToUse() {
        return running != null && running == directive && canMove(running);
    }

    private boolean canMove(Directive current) {
        if (!(bee.level() instanceof ServerLevel world) || world.getGameTime() >= current.until
                || bee.isAngry()) return false;
        return switch (current.behaviour) {
            case FOLLOW_ACTOR, HOVER_NEAR_ACTOR -> current.actorInRange(world, bee) != null;
            case GO_HOME -> isHive(world, current.block) && bee.distanceToSqr(Vec3.atCenterOf(current.block)) > 2.25;
            case GO_TO_BLOCK -> world.isLoaded(current.block) && !world.getBlockState(current.block).isAir();
            case WANDER -> true;
            default -> false;
        };
    }

    @Override
    public void start() {
        running = directive;
        nextPath = Long.MIN_VALUE;
    }

    @Override
    public void stop() {
        if (directive == running) directive = null;
        running = null;
        bee.getNavigation().stop();
    }

    @Override
    public boolean requiresUpdateEveryTick() {
        return true;
    }

    @Override
    public void tick() {
        if (running != directive || running == null || !(bee.level() instanceof ServerLevel world)) return;
        switch (running.behaviour) {
            case FOLLOW_ACTOR, HOVER_NEAR_ACTOR -> {
                LivingEntity actor = running.actorInRange(world, bee);
                if (actor == null) return;
                bee.getLookControl().setLookAt(actor);
                Vec3 point = actor.position().add(0, actor.getBbHeight() * 0.65, 0);
                double radius = running.behaviour == Behaviour.HOVER_NEAR_ACTOR ? 1.5 : 2.0;
                if (bee.distanceToSqr(point) <= radius * radius) {
                    bee.getNavigation().stop();
                } else {
                    moveTo(point, 0, world.getGameTime());
                }
            }
            case GO_HOME -> moveTo(Vec3.atCenterOf(running.block), 1, world.getGameTime());
            case GO_TO_BLOCK -> {
                Vec3 point = Vec3.atCenterOf(running.block);
                if (bee.distanceToSqr(point) <= 1.25 * 1.25) {
                    if (!bee.hasNectar() && world.getBlockState(running.block).is(BlockTags.FLOWERS)) {
                        bee.setSavedFlowerPos(running.block);
                    }
                    directive = null;
                } else {
                    int distance = world.getBlockState(running.block).getCollisionShape(world, running.block).isEmpty() ? 0 : 1;
                    moveTo(point, distance, world.getGameTime());
                }
            }
            case WANDER -> {
                if (bee.distanceToSqr(running.point) < 1) directive = null;
                else moveTo(running.point, 0, world.getGameTime());
            }
            default -> { }
        }
    }

    private void moveTo(Vec3 point, int distance, long now) {
        if (now < nextPath) return;
        nextPath = now + 10;
        bee.getNavigation().moveTo(point.x, point.y, point.z, distance, 1.2);
    }

    private static boolean isHive(ServerLevel world, BlockPos pos) {
        return pos != null && world.isLoaded(pos) && world.getBlockState(pos).is(BlockTags.BEEHIVES);
    }

    private BlockPos findBlock(ServerLevel world, String wanted) {
        Vec3 origin = bee.position();
        Map<Block, String> names = new HashMap<>();
        Map<String, BlockPos> nearest = new LinkedHashMap<>();
        for (BlockPos pos : BlockPos.withinManhattan(bee.blockPosition(), BLOCK_RANGE, BLOCK_RANGE, BLOCK_RANGE)) {
            double distance = origin.distanceToSqr(Vec3.atCenterOf(pos));
            if (distance > BLOCK_RANGE * BLOCK_RANGE || !world.isLoaded(pos) || world.isOutsideBuildHeight(pos)) continue;
            var state = world.getBlockState(pos);
            if (state.isAir()) continue;
            String name = names.computeIfAbsent(state.getBlock(), block -> block.getName().getString());
            BlockPos previous = nearest.get(name);
            if (previous == null || distance < origin.distanceToSqr(Vec3.atCenterOf(previous))) {
                nearest.put(name, pos.immutable());
            }
        }
        return nearest.get(ActionLexicon.closestName(wanted, nearest.keySet()));
    }

    private record Directive(Behaviour behaviour, UUID actor, double rangeSquared, BlockPos block, Vec3 point, long until) {
        LivingEntity actorInRange(ServerLevel world, Bee bee) {
            return actor != null && world.getEntity(actor) instanceof LivingEntity living
                    && BeeReactions.loaded(world, living) && !living.isSpectator()
                    && bee.distanceToSqr(living) <= rangeSquared ? living : null;
        }
    }
}
