package dev.beechat.mixin;

import dev.beechat.BeeBubble;
import dev.beechat.BeeChatClient;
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
    private void beechat$copyBubble(BeeEntity bee, BeeEntityRenderState state, float tickProgress, CallbackInfo ci) {
        state.bodyYaw += BeeChatClient.spinYaw(bee, tickProgress);
        BeeBubble bubble = BeeChatClient.bubbleFor(bee);
        if (bubble != null) {
            state.setData(BeeBubble.KEY, bubble);
        }
    }
}
