package dev.graffiti.mixin;

import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.graffiti.camera.CameraFreezeController;
import dev.graffiti.camera.FrozenCameraSnapshot;
import net.minecraft.client.renderer.Projection;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Применяет асимметричную матрицу перспективной проекции (Matrix4f.setFrustum)
 * только для основной камеры в режиме активного зума окошка на полный экран.
 */
@Mixin(Projection.class)
public abstract class ProjectionZoomMixin {
    @Shadow
    private ProjectionType projectionType;
    @Shadow
    private float zNear;
    @Shadow
    private float zFar;
    @Shadow
    private float perspectiveFov;
    @Shadow
    private float width;
    @Shadow
    private float height;
    @Shadow
    private boolean isMatrixDirty;
    @Shadow
    @Final
    private Matrix4f matrix;
    @Shadow
    private long matrixVersion;

    @Unique
    private long graffiti$appliedZoomVersion = 0L;

    @Inject(method = "getMatrixVersion", at = @At("HEAD"))
    private void graffiti$syncZoomDirtyOnVersionRead(CallbackInfoReturnable<Long> cir) {
        if ((Object) this != CameraFreezeController.getMainCameraProjection()) {
            return;
        }
        long expectedVersion = CameraFreezeController.hasActiveZoom() ? CameraFreezeController.getZoomVersion() : 0L;
        if (this.graffiti$appliedZoomVersion != expectedVersion) {
            this.isMatrixDirty = true;
        }
    }

    @Inject(method = "getMatrix", at = @At("HEAD"), cancellable = true)
    private void graffiti$applyZoomFrustum(Matrix4f out, CallbackInfoReturnable<Matrix4f> cir) {
        if ((Object) this != CameraFreezeController.getMainCameraProjection()
                || this.projectionType != ProjectionType.PERSPECTIVE) {
            return;
        }

        if (!CameraFreezeController.hasActiveZoom()) {
            if (this.graffiti$appliedZoomVersion != 0L) {
                this.isMatrixDirty = true;
                this.graffiti$appliedZoomVersion = 0L;
            }
            return;
        }

        long currentVersion = CameraFreezeController.getZoomVersion();
        FrozenCameraSnapshot.NormalizedWindow activeZoom = CameraFreezeController.getActiveZoom();
        if (activeZoom == null) {
            return;
        }

        if (this.isMatrixDirty || this.graffiti$appliedZoomVersion != currentVersion) {
            boolean zZeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
            float aspect = this.height > 0.0f ? (this.width / this.height) : 1.0f;
            this.matrix.setPerspective(
                    this.perspectiveFov * ((float) Math.PI / 180.0f),
                    aspect,
                    this.zFar,
                    this.zNear,
                    zZeroToOne);
            FrozenCameraSnapshot.applyZoomToPerspectiveMatrix(this.matrix, activeZoom);
            this.isMatrixDirty = false;
            this.matrixVersion++;
            this.graffiti$appliedZoomVersion = currentVersion;
        }
        cir.setReturnValue(out.set(this.matrix));
    }
}
