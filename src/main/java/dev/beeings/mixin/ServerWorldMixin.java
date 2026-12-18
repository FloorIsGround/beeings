package dev.beeings.mixin;

import dev.beeings.BeeingsServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerLevel.class)
abstract class ServerWorldMixin {
    @Inject(method = "gameEvent", at = @At("TAIL"))
    private void beeings$placed(Holder<GameEvent> event, Vec3 position, GameEvent.Context emitter, CallbackInfo ci) {
        if (event == GameEvent.BLOCK_PLACE && emitter.sourceEntity() instanceof Player player
                && emitter.affectedState() != null) {
            BeeingsServer.placed((ServerLevel) (Object) this, BlockPos.containing(position), emitter.affectedState(), player);
        }
    }
}
