package dev.beechat.network;

import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.network.RegistryByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.codec.PacketCodecs;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.util.Identifier;

public final class BeePayloads {
    private BeePayloads() {
    }

    public static void register() {
        PayloadTypeRegistry.playS2C().register(Bubble.ID, Bubble.CODEC);
        PayloadTypeRegistry.playC2S().register(Hello.ID, PacketCodec.unit(new Hello()));
    }

    public record Bubble(int entityId, String mood, boolean high, String text, int spinTicks) implements CustomPayload {
        public static final Id<Bubble> ID = new Id<>(Identifier.of("beechat", "bubble"));
        static final PacketCodec<RegistryByteBuf, Bubble> CODEC = PacketCodec.tuple(
                PacketCodecs.VAR_INT, Bubble::entityId,
                PacketCodecs.string(60), Bubble::mood,
                PacketCodecs.BOOLEAN, Bubble::high,
                PacketCodecs.string(120), Bubble::text,
                PacketCodecs.VAR_INT, Bubble::spinTicks,
                Bubble::new);

        @Override
        public Id<Bubble> getId() {
            return ID;
        }
    }

    // Fabric advertises the receiver during connection setup. The client checks the channel without sending.
    public record Hello() implements CustomPayload {
        public static final Id<Hello> ID = new Id<>(Identifier.of("beechat", "hello"));

        @Override
        public Id<Hello> getId() {
            return ID;
        }
    }
}
