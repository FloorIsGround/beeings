package dev.beechat.loadtestmixin;

import dev.beechat.BeeDirectiveGoal;
import dev.beechat.loadtest.LoadtestCounters;
import net.minecraft.server.world.ServerWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Counts applied AI directives. Read-only HEAD inject. */
@Mixin(BeeDirectiveGoal.class)
abstract class LoadtestBeeDirectiveMixin {
    @Inject(method = "apply", at = @At("HEAD"))
    private void beechat$loadtest$apply(ServerWorld world, net.minecraft.entity.LivingEntity actor,
                                        double range, dev.beechat.mind.BeeMind.Outcome outcome,
                                        CallbackInfoReturnable<Integer> cir) {
        LoadtestCounters.directive();
    }
}
