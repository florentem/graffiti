package dev.graffiti.mixin;

import dev.graffiti.world.WorldContextManager;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Перехватывает события входа, респауна/переключения мира и очистки уровня в ClientPacketListener:
 * передаёт активный ClientPacketListener (ServerData доступна до создания LocalPlayer),
 * фиксирует признак viaLogin и сбрасывает контекст при очистке уровня.
 */
@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin {
    @Inject(
            method = "handleLogin",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/network/PacketProcessor;)V",
                    shift = At.Shift.AFTER
            )
    )
    private void graffiti$onHandleLogin(ClientboundLoginPacket packet, CallbackInfo ci) {
        WorldContextManager.markNextLevelChangeOrigin((ClientPacketListener) (Object) this, true);
    }

    @Inject(
            method = "handleRespawn",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/network/PacketProcessor;)V",
                    shift = At.Shift.AFTER
            )
    )
    private void graffiti$onHandleRespawn(ClientboundRespawnPacket packet, CallbackInfo ci) {
        WorldContextManager.markNextLevelChangeOrigin((ClientPacketListener) (Object) this, false);
    }

    @Inject(method = "clearLevel", at = @At("HEAD"))
    private void graffiti$onClearLevel(CallbackInfo ci) {
        WorldContextManager.onLevelCleared();
    }
}
