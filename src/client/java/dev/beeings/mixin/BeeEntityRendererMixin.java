package dev.beeings.mixin;

import dev.beeings.BeeBubble;
import dev.beeings.BeeingsClient;
import net.minecraft.client.renderer.entity.BeeRenderer;
import net.minecraft.client.renderer.entity.state.BeeRenderState;
import net.minecraft.world.entity.animal.bee.Bee;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BeeRenderer.class)
abstract class BeeEntityRendererMixin {
    @Inject(method = "extractRenderState(Lnet/minecraft/world/entity/animal/bee/Bee;Lnet/minecraft/client/renderer/entity/state/BeeRenderState;F)V",
            at = @At("TAIL"))
    private void beeings$copyBubble(Bee bee, BeeRenderState state, float tickProgress, CallbackInfo ci) {
        state.bodyRot += BeeingsClient.spinYaw(bee, tickProgress);
        // Render states are reused between frames, so clear a bubble that has gone.
        ((BeeBubble.Holder) state).beeings$setBubble(BeeingsClient.bubbleFor(bee));
    }
}
