package dev.beechat.loadtestmixin;

import dev.beechat.loadtest.LoadtestCounters;
import net.minecraft.entity.passive.BeeEntity;
import net.minecraft.server.world.ServerWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Detects inference-job submissions and completions by watching each bee's per-tick state
 * transition of {@code State.inFlight} at the public {@code BeeChatServer.tick} boundary.
 * Read-only: never touches the mod's data, only mirrors its transitions.
 */
@Mixin(dev.beechat.BeeChatServer.class)
abstract class LoadtestBeeChatServerMixin {
    @Inject(method = "tick", at = @At("RETURN"))
    private static void beechat$loadtest$afterBeeTick(ServerWorld world, BeeEntity bee, CallbackInfo ci) {
        LoadtestCounters.onBeeTick(bee);
    }
}
