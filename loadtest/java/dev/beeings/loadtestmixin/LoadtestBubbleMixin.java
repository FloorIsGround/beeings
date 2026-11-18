package dev.beeings.loadtestmixin;

import dev.beeings.loadtest.LoadtestCounters;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Counts constructed bubble payloads (a proxy for bubbles the server tried to send). Read-only. */
@Mixin(dev.beeings.network.BeePayloads.Bubble.class)
abstract class LoadtestBubbleMixin {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void beeings$loadtest$bubble(int entityId, String mood, boolean high, String text,
                                         int spinTicks, CallbackInfo ci) {
        LoadtestCounters.bubble();
    }
}
