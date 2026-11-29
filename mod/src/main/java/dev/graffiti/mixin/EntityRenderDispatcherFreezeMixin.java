package dev.graffiti.mixin;

import dev.graffiti.camera.CameraFreezeController;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Дополнительно подавляет рендер игроков в EntityRenderDispatcher
 * (на случай сторонних модов рендеринга, вызывающих shouldRender напрямую)
 * во время выделения и рисования граффити.
 */
@Mixin(EntityRenderDispatcher.class)
public abstract class EntityRenderDispatcherFreezeMixin {
    @Inject(method = "shouldRender", at = @At("HEAD"), cancellable = true)
    private void graffiti$hidePlayersInDispatcherWhenFrozen(
            Entity entity,
            Frustum frustum,
            double camX,
            double camY,
            double camZ,
            float partialTick,
            CallbackInfoReturnable<Boolean> cir) {
        if (CameraFreezeController.shouldHideWorldEntity(entity)) {
            cir.setReturnValue(false);
        }
    }
}
