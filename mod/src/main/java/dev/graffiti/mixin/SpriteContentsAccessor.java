package dev.graffiti.mixin;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.SpriteContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Доступ к исходным пикселям спрайта блока для инструмента «Пипетка» и анализа текстур.
 */
@Mixin(SpriteContents.class)
public interface SpriteContentsAccessor {
    @Accessor("byMipLevel")
    NativeImage[] graffiti_getByMipLevel();

    @Accessor("originalImage")
    NativeImage graffiti_getOriginalImage();
}
