package dev.beeings.loadtestmixin;

import dev.beeings.BeeingsServer;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

/** Read-only accessor into Beeings's server registry, used only by the loadtest harness. */
@Mixin(BeeingsServer.class)
public interface LoadtestBeeingsServerAccessor {
    @Accessor("SERVERS")
    static Map<MinecraftServer, Object> beeings$loadtest$servers() {
        throw new AssertionError();
    }
}
