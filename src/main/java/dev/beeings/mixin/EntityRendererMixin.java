package dev.beeings.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.beeings.BeeBubble;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.BeeRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(EntityRenderer.class)
abstract class EntityRendererMixin {
    @Shadow
    public abstract Font getFont();

    //? if >=1.21.9 {
    @Inject(method = "submit", at = @At("TAIL"))
    private void beeings$renderBubble(EntityRenderState state, PoseStack matrices,
                                      net.minecraft.client.renderer.SubmitNodeCollector queue,
                                      net.minecraft.client.renderer.state.CameraRenderState camera, CallbackInfo ci) {
        BeeBubble bubble = bubble(state);
        if (bubble != null) bubble.submit(state, getFont(), matrices, queue, camera);
    }
    //?} else {
    /*@Inject(method = "render", at = @At("TAIL"))
    private void beeings$renderBubble(EntityRenderState state, PoseStack matrices,
                                      net.minecraft.client.renderer.MultiBufferSource buffers, int light, CallbackInfo ci) {
        BeeBubble bubble = bubble(state);
        if (bubble != null) bubble.render(state, getFont(), matrices, buffers, light);
    }
    *///?}

    private static BeeBubble bubble(EntityRenderState state) {
        return state instanceof BeeRenderState ? ((BeeBubble.Holder) state).beeings$bubble() : null;
    }
}
