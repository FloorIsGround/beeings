package dev.beechat.loadtestmixin;

import dev.beechat.mind.BeeEvent;
import dev.beechat.loadtest.LoadtestCounters;
import net.minecraft.entity.LivingEntity;
import net.minecraft.block.Block;
import net.minecraft.entity.passive.BeeEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.Vec3d;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Loadtest-only, read-only counters for the server reaction pipeline. No behaviour change:
 * every handler is a HEAD inject that bumps a counter and returns. Targeted by string because
 * BeeReactions is package-private in dev.beechat; handlers therefore capture no arguments
 * (the target method's private parameter types cannot be referenced here).
 *
 * <p>Jobs submitted/finished are counted at the HEAD of submit/finish; latency pairs them in FIFO
 * order, which matches the single worker thread's completion order.
 */
@Mixin(targets = "dev.beechat.BeeReactions")
abstract class LoadtestBeeReactionsMixin {
    @Inject(method = "observe", at = @At("HEAD"))
    private void beechat$loadtest$observe(CallbackInfo ci) {
        LoadtestCounters.observe();
    }

    @Inject(method = "submit", at = @At("HEAD"))
    private void beechat$loadtest$submit(CallbackInfo ci) {
        LoadtestCounters.submitted();
    }

    @Inject(method = "finish", at = @At("HEAD"))
    private void beechat$loadtest$finish(CallbackInfo ci) {
        LoadtestCounters.finished();
    }

    @Inject(method = "nearby", at = @At("HEAD"))
    private void beechat$loadtest$nearby(ServerWorld world, Vec3d origin, BeeEvent.Kind kind,
                                         LivingEntity actor, Block block, CallbackInfo ci) {
        LoadtestCounters.broadcast();
    }

    @Inject(method = "nextArrival", at = @At("HEAD"))
    private static void beechat$loadtest$nextArrival(CallbackInfoReturnable<Object> cir) {
        LoadtestCounters.creatureNear();
    }
}
