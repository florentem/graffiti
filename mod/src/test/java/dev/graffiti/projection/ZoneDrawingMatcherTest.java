package dev.graffiti.projection;

import dev.graffiti.camera.FrozenCameraSnapshot;
import dev.graffiti.canvas.MapArtPalette;
import dev.graffiti.raycast.RayTriangleMath;
import dev.graffiti.render.GraffitiWorldStore;
import net.minecraft.core.BlockPos;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ZoneDrawingMatcherTest {
    @Test
    void matchesVisibleIntersectingDrawingsInRealStackOrder() {
        FrozenCameraSnapshot camera = new FrozenCameraSnapshot(
                new net.minecraft.world.phys.Vec3(0.5, 64.5, -3.5),
                0.0f,
                0.0f,
                70.0f,
                new net.minecraft.world.phys.Vec3(0, 0, 1),
                new net.minecraft.world.phys.Vec3(0, 1, 0),
                new net.minecraft.world.phys.Vec3(1, 0, 0),
                16.0f / 9.0f);
        FrozenCameraSnapshot.NormalizedWindow centerWindow =
                new FrozenCameraSnapshot.NormalizedWindow(0.35, 0.30, 0.65, 0.70);

        // Квад на грани блока (0, 64, 0), обращённой к камере (z = 0, нормаль (0, 0, -1)).
        byte[] frontQuad = RayTriangleMath.packQuadVerts(
                new Vector3f(1, 1, 0),
                new Vector3f(1, 0, 0),
                new Vector3f(0, 0, 0),
                new Vector3f(0, 1, 0));
        int[] pixels = new int[16 * 16];
        pixels[8 * 16 + 8] = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH);

        GraffitiLayerData buried = GraffitiLayerData.fromQuadVerts48(
                "d1", 10L, 2L, "Steve", new BlockPos(0, 64, 0), 2, 2, frontQuad, 16, 16, 1L, pixels, 1L);
        GraffitiLayerData top = GraffitiLayerData.fromQuadVerts48(
                "d2", 20L, 7L, "Alex", new BlockPos(0, 64, 0), 2, 2, frontQuad, 16, 16, 1L, pixels, 2L);
        GraffitiLayerData offscreen = GraffitiLayerData.fromQuadVerts48(
                "d3", 30L, 9L, "Remote", new BlockPos(25, 64, 0), 2, 2, frontQuad, 16, 16, 1L, pixels, 3L);
        GraffitiLayerData hiddenBehindWall = GraffitiLayerData.fromQuadVerts48(
                "d4", 40L, 12L, "Secret", new BlockPos(0, 64, 5), 2, 2, frontQuad, 16, 16, 1L, pixels, 4L);

        List<GraffitiWorldStore.DrawingSummary> candidates = List.of(
                new GraffitiWorldStore.DrawingSummary(false, 40L, 12L, "Secret", List.of(hiddenBehindWall)),
                new GraffitiWorldStore.DrawingSummary(false, 20L, 7L, "Alex", List.of(top)),
                new GraffitiWorldStore.DrawingSummary(false, 30L, 9L, "Remote", List.of(offscreen)),
                new GraffitiWorldStore.DrawingSummary(false, 10L, 2L, "Steve", List.of(buried))
        );

        List<ZoneDrawingMatcher.ZoneDrawingInfo> found = ZoneDrawingMatcher.findIntersectingDrawings(
                camera,
                centerWindow,
                32.0,
                candidates,
                (layer, dir, dist) -> !layer.blockPos().equals(new BlockPos(0, 64, 5)));

        assertEquals(2, found.size());
        assertEquals(10L, found.get(0).drawingId());
        assertEquals("Steve", found.get(0).authorName());
        assertEquals(1, found.get(0).orderIndex());
        assertEquals(2, found.get(0).totalCount());

        assertEquals(20L, found.get(1).drawingId());
        assertEquals("Alex", found.get(1).authorName());
        assertEquals(2, found.get(1).orderIndex());
        assertEquals(2, found.get(1).totalCount());
    }
}
