package dev.graffiti.mixin;

import net.minecraft.client.renderer.culling.Frustum;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Direct access to Frustum.cubeInFrustum without allocating AABB instances per layer.
 */
@Mixin(Frustum.class)
public interface FrustumAccessor {
    @Invoker("cubeInFrustum")
    int graffiti_cubeInFrustum(double minX, double minY, double minZ, double maxX, double maxY, double maxZ);
}
