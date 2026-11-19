package dev.beeings.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

public final class BeePayloads {
    private BeePayloads() {
    }

    public static final StreamCodec<RegistryFriendlyByteBuf, Hello> HELLO_CODEC = StreamCodec.unit(new Hello());

    public record Bubble(int entityId, String mood, boolean high, String text, int spinTicks) implements CustomPacketPayload {
        public static final Type<Bubble> ID = new Type<>(Identifier.fromNamespaceAndPath("beeings", "bubble"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Bubble> CODEC = StreamCodec.composite(
                ByteBufCodecs.VAR_INT, Bubble::entityId,
                ByteBufCodecs.stringUtf8(60), Bubble::mood,
                ByteBufCodecs.BOOL, Bubble::high,
                ByteBufCodecs.stringUtf8(120), Bubble::text,
                ByteBufCodecs.VAR_INT, Bubble::spinTicks,
                Bubble::new);

        @Override
        public Type<Bubble> type() {
            return ID;
        }
    }

    // Never sent: a server running Beeings advertises this channel, and the client only checks that it exists.
    public record Hello() implements CustomPacketPayload {
        public static final Type<Hello> ID = new Type<>(Identifier.fromNamespaceAndPath("beeings", "hello"));

        @Override
        public Type<Hello> type() {
            return ID;
        }
    }
}
