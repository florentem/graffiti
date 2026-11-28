package dev.graffiti.net;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * Полезная нагрузка для безопасной подписки на каналы Xaero (xaerominimap:main и xaeroworldmap:main)
 * при отсутствии модов Xaero у клиента. Читает произвольные входящие байты без ошибок декодирования;
 * разбор подтверждённого LevelMapProperties выполняется в CustomPacketPayloadSnifferMixin.
 */
public record RawChannelPayload(Type<RawChannelPayload> payloadType, byte[] data) implements CustomPacketPayload {
    public static final Type<RawChannelPayload> XAERO_MINIMAP_TYPE =
            new Type<>(Identifier.fromNamespaceAndPath("xaerominimap", "main"));
    public static final Type<RawChannelPayload> XAERO_WORLDMAP_TYPE =
            new Type<>(Identifier.fromNamespaceAndPath("xaeroworldmap", "main"));

    public static StreamCodec<RegistryFriendlyByteBuf, RawChannelPayload> codecFor(Type<RawChannelPayload> type) {
        return CustomPacketPayload.codec(
                (payload, buf) -> buf.writeBytes(payload.data()),
                buf -> {
                    int len = Math.min(Math.max(buf.readableBytes(), 0), 65536);
                    byte[] bytes = new byte[len];
                    if (len > 0) {
                        buf.readBytes(bytes);
                    }
                    // Сбрасываем возможный длинный хвост, чтобы Netty-декодер не ругался на нечитанные байты.
                    if (buf.isReadable()) {
                        buf.skipBytes(buf.readableBytes());
                    }
                    return new RawChannelPayload(type, bytes);
                });
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return payloadType;
    }
}
