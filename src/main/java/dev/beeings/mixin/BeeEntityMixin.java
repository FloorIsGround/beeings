package dev.beeings.mixin;

import dev.beeings.BeeDirectiveGoal;
import net.minecraft.entity.mob.Angerable;
import net.minecraft.entity.passive.BeeEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.storage.WriteView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BeeEntity.class)
abstract class BeeEntityMixin implements BeeDirectiveGoal.Holder {
    @Unique private BeeDirectiveGoal beeings$directive;

    @Inject(method = "initGoals", at = @At("HEAD"))
    private void beeings$addGoal(CallbackInfo ci) {
        BeeEntity bee = (BeeEntity) (Object) this;
        beeings$directive = new BeeDirectiveGoal(bee);
        // Leave vanilla sting and hive entry at priorities 0 and 1.
        bee.getGoalSelector().add(2, beeings$directive);
    }

    @Override
    public BeeDirectiveGoal beeings$goal() {
        return beeings$directive;
    }

    @Inject(method = "tick", at = @At("HEAD"))
    private void beeings$expireAnger(CallbackInfo ci) {
        BeeEntity bee = (BeeEntity) (Object) this;
        if (bee.getEntityWorld() instanceof ServerWorld world) beeings$directive.expireAnger(world);
    }

    @Inject(method = "chooseRandomAngerTime", at = @At("HEAD"), cancellable = true)
    private void beeings$keepAngerDeadline(CallbackInfo ci) {
        if (beeings$directive != null && beeings$directive.ownsAnger()) ci.cancel();
    }

    // A reloaded bee has no directive, so vanilla would refresh this target's anger indefinitely.
    @Inject(method = "writeCustomData", at = @At("TAIL"))
    private void beeings$skipTemporaryAnger(WriteView view, CallbackInfo ci) {
        if (beeings$directive != null && beeings$directive.ownsAnger()) {
            view.putLong(Angerable.ANGER_END_TIME_KEY, Angerable.NO_ANGER_END_TIME);
            view.remove(Angerable.ANGRY_AT_KEY);
        }
    }
}
