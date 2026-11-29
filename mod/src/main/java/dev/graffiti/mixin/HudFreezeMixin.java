package dev.graffiti.mixin;

import dev.graffiti.camera.CameraFreezeController;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Скрывает прицел, хотбар и чат, пока камера заморожена в режимах выделения и рисования граффити.
 */
@Mixin(Hud.class)
public abstract class HudFreezeMixin {
    @Inject(method = "extractCrosshair", at = @At("HEAD"), cancellable = true)
    private void graffiti$hideCrosshairWhenFrozen(
            GuiGraphicsExtractor gui,
            DeltaTracker deltaTracker,
            CallbackInfo ci) {
        if (CameraFreezeController.isFrozen()) {
            ci.cancel();
        }
    }

    @Inject(method = "extractHotbarAndDecorations", at = @At("HEAD"), cancellable = true)
    private void graffiti$hideHotbarWhenFrozen(
            GuiGraphicsExtractor gui,
            DeltaTracker deltaTracker,
            CallbackInfo ci) {
        if (CameraFreezeController.isFrozen()) {
            ci.cancel();
        }
    }

    @Inject(method = "extractChat", at = @At("HEAD"), cancellable = true)
    private void graffiti$hideChatWhenFrozen(
            GuiGraphicsExtractor gui,
            DeltaTracker deltaTracker,
            CallbackInfo ci) {
        if (CameraFreezeController.isFrozen()) {
            ci.cancel();
        }
    }
}
