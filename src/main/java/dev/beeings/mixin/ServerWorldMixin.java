package dev.beeings.mixin;

import dev.beeings.BeeingsServer;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.event.GameEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerWorld.class)
abstract class ServerWorldMixin {
    @Inject(method = "emitGameEvent", at = @At("TAIL"))
    private void beeings$placed(RegistryEntry<GameEvent> event, Vec3d position, GameEvent.Emitter emitter, CallbackInfo ci) {
        if (event == GameEvent.BLOCK_PLACE && emitter.sourceEntity() instanceof PlayerEntity player
                && emitter.affectedState() != null) {
            BeeingsServer.placed((ServerWorld) (Object) this, BlockPos.ofFloored(position), emitter.affectedState(), player);
        }
    }
}
