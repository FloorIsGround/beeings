package dev.beeings.mixin;

import dev.beeings.BeeDirectiveGoal;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.animal.bee.Bee;
import net.minecraft.world.level.storage.ValueOutput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Bee.class)
abstract class BeeEntityMixin implements BeeDirectiveGoal.Holder {
    @Unique private BeeDirectiveGoal beeings$directive;

    @Inject(method = "registerGoals", at = @At("HEAD"))
    private void beeings$addGoal(CallbackInfo ci) {
        Bee bee = (Bee) (Object) this;
        beeings$directive = new BeeDirectiveGoal(bee);
        // Leave vanilla sting and hive entry at priorities 0 and 1.
        bee.getGoalSelector().addGoal(2, beeings$directive);
    }

    @Override
    public BeeDirectiveGoal beeings$goal() {
        return beeings$directive;
    }

    @Inject(method = "tick", at = @At("HEAD"))
    private void beeings$expireAnger(CallbackInfo ci) {
        Bee bee = (Bee) (Object) this;
        if (bee.level() instanceof ServerLevel world) beeings$directive.expireAnger(world);
    }

    @Inject(method = "startPersistentAngerTimer", at = @At("HEAD"), cancellable = true)
    private void beeings$keepAngerDeadline(CallbackInfo ci) {
        if (beeings$directive != null && beeings$directive.ownsAnger()) ci.cancel();
    }

    // A reloaded bee has no directive, so vanilla would refresh this target's anger indefinitely.
    @Inject(method = "addAdditionalSaveData", at = @At("TAIL"))
    private void beeings$skipTemporaryAnger(ValueOutput view, CallbackInfo ci) {
        if (beeings$directive != null && beeings$directive.ownsAnger()) {
            view.putLong(NeutralMob.TAG_ANGER_END_TIME, NeutralMob.NO_ANGER_END_TIME);
            view.discard(NeutralMob.TAG_ANGRY_AT);
        }
    }
}
