package dev.beeings.compat;

import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;

/** Whether an item is a flower. Checked through the block it places, because the {@code flowers} item tag
 *  is missing on some versions (1.21.4, 26.3). */
public final class Flowers {
    private Flowers() {
    }

    public static boolean isFlower(ItemStack stack) {
        return stack.getItem() instanceof BlockItem item && item.getBlock().defaultBlockState().is(BlockTags.FLOWERS);
    }
}
