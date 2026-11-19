package dev.beeings.loadtestmixin;

import dev.beeings.BeeDirectiveGoal;
import dev.beeings.loadtest.LoadtestCounters;
import net.minecraft.server.level.ServerLevel;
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
            target = "Ldev/beeings/BeeDirectiveGoal;directive:Ldev/beeings/BeeDirectiveGoal$Directive;"))
    private void beeings$loadtest$apply(ServerLevel world, net.minecraft.world.entity.LivingEntity actor,
                                        double range, dev.beeings.mind.BeeMind.Outcome outcome,
                                        CallbackInfoReturnable<Integer> cir) {
        LoadtestCounters.directive();
    }
}
