package dev.graffiti.projection;

import net.minecraft.core.BlockPos;

/**
 * Уникальный ключ поверхности 3D-модели в мире: координаты блока + индекс квада модели (surfaceId).
 */
public record SurfaceKey(long packedPos, int surfaceId) {
    public static SurfaceKey of(BlockPos pos, int surfaceId) {
        return new SurfaceKey(pos.asLong(), surfaceId);
    }
}
