package dev.graffiti.mixin;

import dev.graffiti.world.ExternalWorldIdCodec;
import dev.graffiti.world.WorldContextManager;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Недеструктивный перехват входящих custom payload каналов Xaero и worldinfo:world_id.
 * Работает без регистрации этих каналов в Fabric PayloadTypeRegistry, благодаря чему
 * не конфликтует с установленными модами Xaero/JourneyMap/VoxelMap.
 */
@Mixin(targets = "net.minecraft.network.protocol.common.custom.CustomPacketPayload$1")
public abstract class CustomPacketPayloadSnifferMixin {
    @Inject(
            method = "decode(Lnet/minecraft/network/FriendlyByteBuf;)Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload;",
            at = @At("HEAD")
    )
    private void graffiti$sniffWorldIdPayload(
            FriendlyByteBuf buf,
            CallbackInfoReturnable<CustomPacketPayload> cir) {
        if (buf == null || !buf.isReadable()) {
            return;
        }
        int savedIndex = buf.readerIndex();
        try {
            Identifier channelId = buf.readIdentifier();
            String channel = channelId.toString();
            if (ExternalWorldIdCodec.isSupportedChannel(channel)) {
                int readable = buf.readableBytes();
                if (readable > 0 && readable <= 4096) {
                    byte[] payload = new byte[readable];
                    buf.readBytes(payload);
                    WorldContextManager.onExternalPayloadRaw(channel, payload);
                }
            }
        } catch (RuntimeException ignored) {
            // Игнорируем некорректный буфер; индекс чтения восстанавливается ниже.
        } finally {
            buf.readerIndex(savedIndex);
        }
    }
}
