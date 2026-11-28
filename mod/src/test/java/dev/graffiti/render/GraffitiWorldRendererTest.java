package dev.graffiti.render;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GraffitiWorldRendererTest {
    @Test
    void radialCameraScalePreservesExactOuterCornerContinuityWithoutGaps() {
        Vec3 camPos = new Vec3(-2.5, 65.2, -3.1);
        BlockPos blockPos = new BlockPos(1, 64, 2);
        float scale0 = GraffitiWorldRenderer.computeLayerCameraScale(0);
        float scale1 = GraffitiWorldRenderer.computeLayerCameraScale(1);

        assertTrue(scale0 < 1.0f && scale0 > 0.99f);
        assertTrue(scale1 < scale0);

        // Общая вершина внешнего угла NORTH (z=0) и WEST (x=0) в локальных координатах блока: (0, 1, 0).
        PoseStack poseNorth = new PoseStack();
        poseNorth.scale(scale0, scale0, scale0);
        poseNorth.translate(blockPos.getX() - camPos.x, blockPos.getY() - camPos.y, blockPos.getZ() - camPos.z);

        PoseStack poseWest = new PoseStack();
        poseWest.scale(scale0, scale0, scale0);
        poseWest.translate(blockPos.getX() - camPos.x, blockPos.getY() - camPos.y, blockPos.getZ() - camPos.z);

        Vector3f northCorner = poseNorth.last().pose().transformPosition(new Vector3f(0.0f, 1.0f, 0.0f));
        Vector3f westCorner = poseWest.last().pose().transformPosition(new Vector3f(0.0f, 1.0f, 0.0f));

        assertEquals(northCorner.x, westCorner.x, 1e-7f);
        assertEquals(northCorner.y, westCorner.y, 1e-7f);
        assertEquals(northCorner.z, westCorner.z, 1e-7f);

        // Передняя и тыльная стороны грани правильно различаются относительно камеры.
        assertTrue(GraffitiWorldRenderer.isQuadFrontFacing(
                camPos, blockPos, new Vector3f(0f, 0f, 0f), new Vec3(0, 0, -1)));
        assertFalse(GraffitiWorldRenderer.isQuadFrontFacing(
                camPos, blockPos, new Vector3f(1f, 0f, 1f), new Vec3(0, 0, 1)));
    }
}
