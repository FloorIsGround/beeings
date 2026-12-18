package dev.beeings.loadtest;

import com.mojang.authlib.GameProfile;
import dev.beeings.platform.BeeingsPlatform;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import java.nio.file.Path;

/**
 * A plain-vanilla fake player, identical on every loader (the loaders' own fake players differ). It has a game
 * listener without a network channel that drops every packet, and it does not tick, like Fabric API's FakePlayer
 * which earlier Fabric-only results used.
 */
final class LoadBot extends ServerPlayer {
    LoadBot(ServerLevel level, GameProfile profile) {
        super(level.getServer(), level, profile, ClientInformation.createDefault());
        this.connection = new Listener(this, profile);
    }

    @Override
    public void tick() {
    }

    /**
     * Bots have no client, so Beeings must treat them like vanilla clients (no payloads). Loaders answer
     * "can send?" by asking the connection's netty channel, which a bot doesn't have, so answer for them.
     */
    static void installPlatformFilter() {
        BeeingsPlatform loader = BeeingsPlatform.get();
        if (loader instanceof BotFilter) return;
        BeeingsPlatform.install(new BotFilter(loader));
    }

    private record BotFilter(BeeingsPlatform loader) implements BeeingsPlatform {
        @Override
        public Path configDir() {
            return loader.configDir();
        }

        @Override
        public boolean canSend(ServerPlayer player, CustomPacketPayload.Type<?> type) {
            return !(player instanceof LoadBot) && loader.canSend(player, type);
        }

        @Override
        public void send(ServerPlayer player, CustomPacketPayload payload) {
            if (!(player instanceof LoadBot)) loader.send(player, payload);
        }
    }

    private static final class Listener extends ServerGamePacketListenerImpl {
        Listener(ServerPlayer player, GameProfile profile) {
            super(player.level().getServer(), new net.minecraft.network.Connection(PacketFlow.SERVERBOUND), player,
                    CommonListenerCookie.createInitial(profile, false));
        }

        @Override
        public void send(Packet<?> packet, ChannelFutureListener listener) {
        }
    }
}
