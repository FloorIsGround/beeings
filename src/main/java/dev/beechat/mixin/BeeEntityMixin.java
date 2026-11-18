package dev.beechat.mixin;

import dev.beechat.BeeChatServer;
import dev.beechat.BeeDirectiveGoal;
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
    @Unique private BeeDirectiveGoal beechat$directive;

    @Inject(method = "initGoals", at = @At("HEAD"))
    private void beechat$addGoal(CallbackInfo ci) {
        BeeEntity bee = (BeeEntity) (Object) this;
        beechat$directive = new BeeDirectiveGoal(bee);
        // Leave vanilla sting and hive entry at priorities 0 and 1.
        bee.getGoalSelector().add(2, beechat$directive);
    }

    @Override
    public BeeDirectiveGoal beechat$goal() {
        return beechat$directive;
    }

    @Inject(method = "tick", at = @At("HEAD"))
    private void beechat$expireAnger(CallbackInfo ci) {
        BeeEntity bee = (BeeEntity) (Object) this;
        if (bee.getEntityWorld() instanceof ServerWorld world) beechat$directive.expireAnger(world);
    }

    @Inject(method = "tick", at = @At("TAIL"))
    private void beechat$tick(CallbackInfo ci) {
        BeeEntity bee = (BeeEntity) (Object) this;
        if (bee.getEntityWorld() instanceof ServerWorld world) {
            BeeChatServer.tick(world, bee);
        }
    }

    @Inject(method = "chooseRandomAngerTime", at = @At("HEAD"), cancellable = true)
    private void beechat$keepAngerDeadline(CallbackInfo ci) {
        if (beechat$directive != null && beechat$directive.ownsAnger()) ci.cancel();
    }

    // A reloaded bee has no directive, so vanilla would refresh this target's anger indefinitely.
    @Inject(method = "writeCustomData", at = @At("TAIL"))
    private void beechat$skipTemporaryAnger(WriteView view, CallbackInfo ci) {
        if (beechat$directive != null && beechat$directive.ownsAnger()) {
            view.putLong(Angerable.ANGER_END_TIME_KEY, Angerable.NO_ANGER_END_TIME);
            view.remove(Angerable.ANGRY_AT_KEY);
        }
    }
}
