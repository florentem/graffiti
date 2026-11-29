package dev.graffiti.mixin;

import dev.graffiti.camera.CameraFreezeController;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Скрывает игроков (включая тени, никнеймы, экипировку, обводку и F3+B-хитбоксы)
 * из извлечения 3D-сцены на время выделения и рисования граффити.
 */
@Mixin(LevelExtractor.class)
public abstract class LevelExtractorFreezeMixin {
    @Inject(method = "isEntityVisible", at = @At("HEAD"), cancellable = true)
    private void graffiti$hidePlayersInLevelExtractionWhenFrozen(
            Entity entity,
            Frustum frustum,
            double camX,
            double camY,
            double camZ,
            float partialTick,
            long chunkSectionFadeMillis,
            CallbackInfoReturnable<Boolean> cir) {
        if (CameraFreezeController.shouldHideWorldEntity(entity)) {
            cir.setReturnValue(false);
        }
    }
}
