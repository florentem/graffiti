package dev.graffiti.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.graffiti.camera.CameraFreezeController;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Убирает покачивание камеры (bobView / bobHurt) и руку с предметом первого лица
 * при заморозке камеры в режимах выделения и рисования граффити.
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererFreezeMixin {
    @Inject(method = "bobView", at = @At("HEAD"), cancellable = true)
    private void graffiti$disableBobView(CameraRenderState state, PoseStack poseStack, CallbackInfo ci) {
        if (CameraFreezeController.isFrozen()) {
            ci.cancel();
        }
    }

    @Inject(method = "bobHurt", at = @At("HEAD"), cancellable = true)
    private void graffiti$disableBobHurt(CameraRenderState state, PoseStack poseStack, CallbackInfo ci) {
        if (CameraFreezeController.isFrozen()) {
            ci.cancel();
        }
    }

    @Inject(method = "renderItemInHand", at = @At("HEAD"), cancellable = true)
    private void graffiti$hideHandWhileFrozen(
            CameraRenderState cameraState,
            PlayerRenderState playerState,
            GpuTextureView target,
            CallbackInfo ci) {
        if (CameraFreezeController.isFrozen()) {
            ci.cancel();
        }
    }
}
