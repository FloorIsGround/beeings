package dev.beeings.mixin;

import dev.beeings.BeeBubble;
import net.minecraft.client.renderer.entity.state.BeeRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(BeeRenderState.class)
abstract class BeeRenderStateMixin implements BeeBubble.Holder {
    @Unique
    private BeeBubble beeings$bubble;

    @Override
    public BeeBubble beeings$bubble() {
        return beeings$bubble;
    }

    @Override
    public void beeings$setBubble(BeeBubble bubble) {
        beeings$bubble = bubble;
    }
}
