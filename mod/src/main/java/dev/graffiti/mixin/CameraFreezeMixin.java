package dev.graffiti.mixin;

import dev.graffiti.camera.CameraFreezeController;
import dev.graffiti.camera.FrozenCameraSnapshot;
import net.minecraft.client.Camera;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Замораживает позицию, углы и FOV камеры при активном режиме выделения/рисования,
 * удерживая ровно ту перспективу, в которой игрок нажал горячую клавишу.
 */
@Mixin(Camera.class)
public abstract class CameraFreezeMixin {
    @Shadow
    protected abstract void setRotation(float yRot, float xRot);

    @Shadow
    protected abstract void setPosition(Vec3 pos);

    @Inject(method = "alignWithEntity", at = @At("HEAD"), cancellable = true)
    private void graffiti$freezeAlignWithEntity(float partialTick, CallbackInfo ci) {
        if (!CameraFreezeController.isFrozen()) {
            return;
        }
        FrozenCameraSnapshot snap = CameraFreezeController.getSnapshot();
        if (snap != null) {
            this.setPosition(snap.position());
            this.setRotation(snap.yRot(), snap.xRot());
            ci.cancel();
        }
    }

    @Inject(method = "calculateFov", at = @At("HEAD"), cancellable = true)
    private void graffiti$freezeFov(float partialTick, CallbackInfoReturnable<Float> cir) {
        if (!CameraFreezeController.isFrozen()) {
            return;
        }
        FrozenCameraSnapshot snap = CameraFreezeController.getSnapshot();
        if (snap != null) {
            cir.setReturnValue(snap.fovDegrees());
        }
    }
}
