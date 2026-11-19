package dev.beeings.loadtestmixin;

import dev.beeings.brain.BeeBrain;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.WeakHashMap;
import net.minecraft.world.entity.animal.bee.Bee;

/**
 * Read-only accessors into the per-server reaction state, used only by the loadtest harness.
 * Targeted by string because BeeReactions is package-private in dev.beeings. The field's exact
 * declared types must be used (WeakHashMap for states).
 */
@Mixin(targets = "dev.beeings.BeeReactions")
public interface LoadtestBeeReactionsAccessor {
    @Accessor("brain")
    BeeBrain beeings$loadtest$brain();

    @Accessor("states")
    WeakHashMap<Bee, Object> beeings$loadtest$states();
}
