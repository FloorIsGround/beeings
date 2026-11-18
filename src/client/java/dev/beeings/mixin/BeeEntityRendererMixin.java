package dev.beeings.mixin;

import dev.beeings.BeeBubble;
import dev.beeings.BeeingsClient;
import net.minecraft.client.render.entity.BeeEntityRenderer;
import net.minecraft.client.render.entity.state.BeeEntityRenderState;
import net.minecraft.entity.passive.BeeEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BeeEntityRenderer.class)
abstract class BeeEntityRendererMixin {
    @Inject(method = "updateRenderState(Lnet/minecraft/entity/passive/BeeEntity;Lnet/minecraft/client/render/entity/state/BeeEntityRenderState;F)V",
            at = @At("TAIL"))
    private void beeings$copyBubble(BeeEntity bee, BeeEntityRenderState state, float tickProgress, CallbackInfo ci) {
        state.bodyYaw += BeeingsClient.spinYaw(bee, tickProgress);
        BeeBubble bubble = BeeingsClient.bubbleFor(bee);
        if (bubble != null) {
            state.setData(BeeBubble.KEY, bubble);
        }
    }
}
