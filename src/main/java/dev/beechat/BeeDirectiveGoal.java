package dev.beechat;

import dev.beechat.mind.ActionLexicon;
import dev.beechat.mind.BeeMind.Behaviour;
import dev.beechat.mind.BeeMind.Outcome;
import net.minecraft.block.Block;
import net.minecraft.entity.LazyEntityReference;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.ai.AboveGroundTargeting;
import net.minecraft.entity.ai.goal.Goal;
import net.minecraft.entity.passive.BeeEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

public final class BeeDirectiveGoal extends Goal {
    public interface Holder {
        BeeDirectiveGoal beechat$goal();
    }

    private static final int DURATION = 100;
    private static final int SPIN_TICKS = 60;
    private static final int BLOCK_RANGE = 8;
    private final BeeEntity bee;
    private Directive directive;
    private Directive running;
    private long nextPath;

    public BeeDirectiveGoal(BeeEntity bee) {
        this.bee = bee;
        setControls(EnumSet.of(Control.MOVE, Control.LOOK));
    }

    int apply(ServerWorld world, LivingEntity actor, double range, Outcome outcome) {
        Behaviour behaviour = outcome.behaviour();
        BlockPos block = null;
        Vec3d point = null;
        if (behaviour == Behaviour.GO_TO_BLOCK) {
            block = findBlock(world, outcome.blockTarget());
            if (block == null) behaviour = outcome.fallback();
        }
        switch (behaviour) {
            case NONE -> { return 0; }
            case ANGER_AT_ACTOR -> {
                // An already-angry bee keeps its current anger: a late reply about another creature must not
                // retarget (and shorten) vanilla revenge or hive defence.
                if (actor == null || bee.hasAngerTime() || bee.hasStung() || !bee.canTarget(actor) || actor.isSpectator()
                        || actor instanceof PlayerEntity player && player.isCreative()) return 0;
            }
            case FOLLOW_ACTOR, HOVER_NEAR_ACTOR -> {
                if (actor == null || bee.hasAngerTime()) return 0;
            }
            case GO_HOME -> {
                block = bee.getHivePos();
                if (!isHive(world, block) || bee.hasAngerTime()) return 0;
            }
            case WANDER -> {
                if (bee.hasAngerTime()) return 0;
                double angle = bee.getRandom().nextDouble() * 2 * Math.PI;
                point = AboveGroundTargeting.find(bee, 5, 3, Math.cos(angle), Math.sin(angle), (float) (Math.PI / 2), 2, 1);
                if (point == null) return 0;
            }
            case GO_TO_BLOCK -> {
                if (bee.hasAngerTime()) return 0;
            }
            case SPIN -> {
                if (bee.hasAngerTime()) return 0;
            }
        }

        int duration = behaviour == Behaviour.SPIN ? SPIN_TICKS : DURATION;
        directive = new Directive(behaviour, actor == null ? null : actor.getUuid(), range * range,
                block, point, world.getTime() + duration);
        if (behaviour == Behaviour.ANGER_AT_ACTOR) {
            bee.setTarget(actor);
            bee.setAngryAt(LazyEntityReference.of(actor));
            bee.setAngerDuration(duration);
        }
        return behaviour == Behaviour.SPIN ? SPIN_TICKS : 0;
    }

    public boolean ownsAnger() {
        LivingEntity target = bee.getTarget();
        return directive != null && directive.behaviour == Behaviour.ANGER_AT_ACTOR
                && bee.getAngryAt() != null && directive.actor.equals(bee.getAngryAt().getUuid())
                && (target == null || directive.actor.equals(target.getUuid()));
    }

    public void expireAnger(ServerWorld world) {
        Directive current = directive;
        if (current == null || current.behaviour != Behaviour.ANGER_AT_ACTOR) return;
        if (!ownsAnger()) {
            directive = null;
        } else {
            LivingEntity actor = current.actorInRange(world, bee);
            if (world.getTime() >= current.until || actor == null || !bee.canTarget(actor)
                    || actor instanceof PlayerEntity player && player.isCreative()) {
                bee.stopAnger();
                directive = null;
            }
        }
    }

    @Override
    public boolean canStart() {
        return directive != null && canMove(directive);
    }

    @Override
    public boolean shouldContinue() {
        return running != null && running == directive && canMove(running);
    }

    private boolean canMove(Directive current) {
        if (!(bee.getEntityWorld() instanceof ServerWorld world) || world.getTime() >= current.until
                || bee.hasAngerTime()) return false;
        return switch (current.behaviour) {
            case FOLLOW_ACTOR, HOVER_NEAR_ACTOR -> current.actorInRange(world, bee) != null;
            case GO_HOME -> isHive(world, current.block) && bee.squaredDistanceTo(Vec3d.ofCenter(current.block)) > 2.25;
            case GO_TO_BLOCK -> world.isPosLoaded(current.block) && !world.getBlockState(current.block).isAir();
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
    public boolean shouldRunEveryTick() {
        return true;
    }

    @Override
    public void tick() {
        if (running != directive || running == null || !(bee.getEntityWorld() instanceof ServerWorld world)) return;
        switch (running.behaviour) {
            case FOLLOW_ACTOR, HOVER_NEAR_ACTOR -> {
                LivingEntity actor = running.actorInRange(world, bee);
                if (actor == null) return;
                bee.getLookControl().lookAt(actor);
                Vec3d point = actor.getEntityPos().add(0, actor.getHeight() * 0.65, 0);
                double radius = running.behaviour == Behaviour.HOVER_NEAR_ACTOR ? 1.5 : 2.0;
                if (bee.squaredDistanceTo(point) <= radius * radius) {
                    bee.getNavigation().stop();
                } else {
                    moveTo(point, 0, world.getTime());
                }
            }
            case GO_HOME -> moveTo(Vec3d.ofCenter(running.block), 1, world.getTime());
            case GO_TO_BLOCK -> {
                Vec3d point = Vec3d.ofCenter(running.block);
                if (bee.squaredDistanceTo(point) <= 1.25 * 1.25) {
                    if (!bee.hasNectar() && world.getBlockState(running.block).isIn(BlockTags.FLOWERS)) {
                        bee.setFlowerPos(running.block);
                    }
                    directive = null;
                } else {
                    int distance = world.getBlockState(running.block).getCollisionShape(world, running.block).isEmpty() ? 0 : 1;
                    moveTo(point, distance, world.getTime());
                }
            }
            case WANDER -> {
                if (bee.squaredDistanceTo(running.point) < 1) directive = null;
                else moveTo(running.point, 0, world.getTime());
            }
            default -> { }
        }
    }

    private void moveTo(Vec3d point, int distance, long now) {
        if (now < nextPath) return;
        nextPath = now + 10;
        bee.getNavigation().startMovingTo(point.x, point.y, point.z, distance, 1.2);
    }

    private static boolean isHive(ServerWorld world, BlockPos pos) {
        return pos != null && world.isPosLoaded(pos) && world.getBlockState(pos).isIn(BlockTags.BEEHIVES);
    }

    private BlockPos findBlock(ServerWorld world, String wanted) {
        Vec3d origin = bee.getEntityPos();
        Map<Block, String> names = new HashMap<>();
        Map<String, BlockPos> nearest = new LinkedHashMap<>();
        for (BlockPos pos : BlockPos.iterateOutwards(bee.getBlockPos(), BLOCK_RANGE, BLOCK_RANGE, BLOCK_RANGE)) {
            double distance = origin.squaredDistanceTo(Vec3d.ofCenter(pos));
            if (distance > BLOCK_RANGE * BLOCK_RANGE || !world.isPosLoaded(pos) || world.isOutOfHeightLimit(pos)) continue;
            var state = world.getBlockState(pos);
            if (state.isAir()) continue;
            String name = names.computeIfAbsent(state.getBlock(), block -> block.getName().getString());
            BlockPos previous = nearest.get(name);
            if (previous == null || distance < origin.squaredDistanceTo(Vec3d.ofCenter(previous))) {
                nearest.put(name, pos.toImmutable());
            }
        }
        return nearest.get(ActionLexicon.closestName(wanted, nearest.keySet()));
    }

    private record Directive(Behaviour behaviour, UUID actor, double rangeSquared, BlockPos block, Vec3d point, long until) {
        LivingEntity actorInRange(ServerWorld world, BeeEntity bee) {
            return actor != null && world.getEntity(actor) instanceof LivingEntity living
                    && BeeReactions.loaded(world, living) && !living.isSpectator()
                    && bee.squaredDistanceTo(living) <= rangeSquared ? living : null;
        }
    }
}
