package dev.beechat.loadtestmixin;

import dev.beechat.BeeChatServer;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

/** Read-only accessor into BeeChat's server registry, used only by the loadtest harness. */
@Mixin(BeeChatServer.class)
public interface LoadtestBeeChatServerAccessor {
    @Accessor("SERVERS")
    static Map<MinecraftServer, Object> beechat$loadtest$servers() {
        throw new AssertionError();
    }
}
