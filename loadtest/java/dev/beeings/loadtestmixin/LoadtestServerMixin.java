package dev.beeings.loadtestmixin;

import dev.beeings.loadtest.BeeingsLoadTest;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

/** Drives the harness from vanilla's server tick, so no loader event API is involved. */
@Mixin(MinecraftServer.class)
abstract class LoadtestServerMixin {
    @Inject(method = "tickServer", at = @At("TAIL"))
    private void beeings$loadtest$tick(BooleanSupplier hasTimeLeft, CallbackInfo ci) {
        BeeingsLoadTest.serverTickEnd((MinecraftServer) (Object) this);
    }

    @Inject(method = "stopServer", at = @At("HEAD"))
    private void beeings$loadtest$stopping(CallbackInfo ci) {
        BeeingsLoadTest.serverStopping((MinecraftServer) (Object) this);
    }
}
