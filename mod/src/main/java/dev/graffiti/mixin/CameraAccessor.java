package dev.graffiti.mixin;

import net.minecraft.client.Camera;
import net.minecraft.client.renderer.Projection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Доступ к экземпляру Projection основной камеры для оптического зума выбранного окошка.
 */
@Mixin(Camera.class)
public interface CameraAccessor {
    @Accessor("projection")
    Projection graffiti_getProjection();
}
