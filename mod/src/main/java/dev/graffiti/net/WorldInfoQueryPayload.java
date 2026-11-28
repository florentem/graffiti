package dev.graffiti.net;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * Полезная нагрузка для отправки запроса world_id на канал worldinfo:world_id.
 * Регистрируется в Fabric PayloadTypeRegistry только при старте клиента и только
 * если канал ещё не занят другим установленным модом (JourneyMap / VoxelMap).
 */
public record WorldInfoQueryPayload(byte[] data) implements CustomPacketPayload {
    public static final Identifier CHANNEL_ID = Identifier.fromNamespaceAndPath("worldinfo", "world_id");
    public static final Type<WorldInfoQueryPayload> TYPE = new Type<>(CHANNEL_ID);
    public static final StreamCodec<FriendlyByteBuf, WorldInfoQueryPayload> CODEC = CustomPacketPayload.codec(
            (payload, buf) -> buf.writeBytes(payload.data()),
            buf -> {
                byte[] bytes = new byte[buf.readableBytes()];
                buf.readBytes(bytes);
                return new WorldInfoQueryPayload(bytes);
            });

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
