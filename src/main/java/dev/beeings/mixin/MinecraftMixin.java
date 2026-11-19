package dev.beeings.mixin;

import dev.beeings.BeeingsClient;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Drives the client fallback from vanilla's client tick, so it behaves the same on every loader. (Forge's
 *  ClientTickEvent.Post reached a listener only once on 1.21.11.) */
@Mixin(Minecraft.class)
abstract class MinecraftMixin {
    @Inject(method = "tick", at = @At("TAIL"))
    private void beeings$tick(CallbackInfo ci) {
        BeeingsClient.tick((Minecraft) (Object) this);
    }
}
