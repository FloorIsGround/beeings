package dev.beechat.mixin;

import dev.beechat.BeeChatServer;
import net.minecraft.block.BeehiveBlock;
import net.minecraft.block.BlockState;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(BeehiveBlock.class)
abstract class BeehiveBlockMixin {
    // These calls are after harvesting succeeds, inside the two branches of vanilla's campfire check.
    @Inject(method = "onUseWithItem", at = @At(value = "INVOKE", shift = At.Shift.AFTER, target =
            "Lnet/minecraft/block/BeehiveBlock;takeHoney(Lnet/minecraft/world/World;Lnet/minecraft/block/BlockState;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/entity/player/PlayerEntity;Lnet/minecraft/block/entity/BeehiveBlockEntity$BeeState;)V"))
    private void beechat$unsmoked(ItemStack stack, BlockState state, World world, BlockPos pos, PlayerEntity player,
                                  Hand hand, BlockHitResult hit, CallbackInfoReturnable<ActionResult> cir) {
        if (world instanceof ServerWorld serverWorld) BeeChatServer.harvested(serverWorld, pos, state, player, false);
    }

    @Inject(method = "onUseWithItem", at = @At(value = "INVOKE", shift = At.Shift.AFTER, target =
            "Lnet/minecraft/block/BeehiveBlock;takeHoney(Lnet/minecraft/world/World;Lnet/minecraft/block/BlockState;Lnet/minecraft/util/math/BlockPos;)V"))
    private void beechat$smoked(ItemStack stack, BlockState state, World world, BlockPos pos, PlayerEntity player,
                                Hand hand, BlockHitResult hit, CallbackInfoReturnable<ActionResult> cir) {
        if (world instanceof ServerWorld serverWorld) BeeChatServer.harvested(serverWorld, pos, state, player, true);
    }
}
