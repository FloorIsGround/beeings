package dev.beeings.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.beeings.BeeBubble;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.BeeRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.state.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(EntityRenderer.class)
abstract class EntityRendererMixin {
    @Shadow
    public abstract Font getFont();

    @Inject(method = "submit", at = @At("TAIL"))
    private void beeings$renderBubble(EntityRenderState state, PoseStack matrices,
                                      SubmitNodeCollector queue, CameraRenderState camera, CallbackInfo ci) {
        if (state instanceof BeeRenderState) {
            BeeBubble bubble = ((BeeBubble.Holder) state).beeings$bubble();
            if (bubble != null) {
                bubble.submit(state, getFont(), matrices, queue, camera);
            }
        }
    }
}
