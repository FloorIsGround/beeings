package dev.beechat.loadtestmixin;

import dev.beechat.BeeDirectiveGoal;
import dev.beechat.loadtest.LoadtestCounters;
import net.minecraft.server.world.ServerWorld;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Counts applied AI directives. Injects where {@code apply} stores the new directive, i.e. after every
 * guard that can reject it, so rejected directives are not counted. Read-only.
 */
@Mixin(BeeDirectiveGoal.class)
abstract class LoadtestBeeDirectiveMixin {
    @Inject(method = "apply", at = @At(value = "FIELD", opcode = Opcodes.PUTFIELD,
            target = "Ldev/beechat/BeeDirectiveGoal;directive:Ldev/beechat/BeeDirectiveGoal$Directive;"))
    private void beechat$loadtest$apply(ServerWorld world, net.minecraft.entity.LivingEntity actor,
                                        double range, dev.beechat.mind.BeeMind.Outcome outcome,
                                        CallbackInfoReturnable<Integer> cir) {
        LoadtestCounters.directive();
    }
}
