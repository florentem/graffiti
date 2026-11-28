package dev.graffiti.mixin;

import net.minecraft.world.level.biome.BiomeManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Доступ к обфусцированному приватному полю biomeZoomSeed в BiomeManager (аналогично Bobby).
 */
@Mixin(BiomeManager.class)
public interface BiomeManagerAccessor {
    @Accessor("biomeZoomSeed")
    long graffiti_getBiomeZoomSeed();
}
