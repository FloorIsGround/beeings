package dev.beeings.platform;

import dev.beeings.network.BeePayloads;
import net.minecraft.server.level.ServerPlayer;

import java.nio.file.Path;
import java.util.Objects;

/**
 * The few things Beeings needs from a mod loader. Everything else in Beeings is plain Minecraft code; each loader's
 * entrypoint installs its implementation before anything else runs and forwards its events to the common hooks.
 */
public interface BeeingsPlatform {
    /** Where {@code beeings.json} lives. */
    Path configDir();

    /** Whether this player's client understands bubble packets (vanilla clients don't). */
    boolean canSendBubble(ServerPlayer player);

    void sendBubble(ServerPlayer player, BeePayloads.Bubble bubble);

    static BeeingsPlatform get() {
        return Holder.platform;
    }

    static void install(BeeingsPlatform platform) {
        Holder.platform = Objects.requireNonNull(platform);
    }

    final class Holder {
        private static volatile BeeingsPlatform platform;

        private Holder() {
        }
    }
}
