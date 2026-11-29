package dev.graffiti.projection;

import dev.graffiti.raycast.RayTriangleMath;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.joml.Vector3fc;

import java.util.Arrays;
import java.util.UUID;

/**
 * Неизменяемый слой граффити на конкретном кваде 3D-модели блока
 * (используется для 3D-рендера в мире, локального предпросмотра и сетевой синхронизации).
 */
public record GraffitiLayerData(
        String cacheKey,
        long drawingId,
        long seq,
        UUID authorUuid,
        String authorName,
        BlockPos blockPos,
        int surfaceId,
        int face,
        Vector3fc p0,
        Vector3fc p1,
        Vector3fc p2,
        Vector3fc p3,
        Vec3 normal,
        int width,
        int height,
        long blockHash,
        int[] pixelsArgb,
        long revision) {

    public GraffitiLayerData {
        pixelsArgb = Arrays.copyOf(pixelsArgb, pixelsArgb.length);
    }

    public GraffitiLayerData(
            String cacheKey,
            long drawingId,
            long seq,
            String authorName,
            BlockPos blockPos,
            int surfaceId,
            int face,
            Vector3fc p0,
            Vector3fc p1,
            Vector3fc p2,
            Vector3fc p3,
            Vec3 normal,
            int width,
            int height,
            long blockHash,
            int[] pixelsArgb,
            long revision) {
        this(cacheKey, drawingId, seq, null, authorName, blockPos, surfaceId, face,
                p0, p1, p2, p3, normal, width, height, blockHash, pixelsArgb, revision);
    }

    public static GraffitiLayerData fromQuadVerts48(
            String cacheKey,
            long drawingId,
            long seq,
            String authorName,
            BlockPos blockPos,
            int surfaceId,
            int face,
            byte[] quadVerts48,
            int width,
            int height,
            long blockHash,
            int[] pixelsArgb,
            long revision) {
        return fromQuadVerts48(
                cacheKey, drawingId, seq, null, authorName, blockPos, surfaceId, face,
                quadVerts48, width, height, blockHash, pixelsArgb, revision);
    }

    public static GraffitiLayerData fromQuadVerts48(
            String cacheKey,
            long drawingId,
            long seq,
            UUID authorUuid,
            String authorName,
            BlockPos blockPos,
            int surfaceId,
            int face,
            byte[] quadVerts48,
            int width,
            int height,
            long blockHash,
            int[] pixelsArgb,
            long revision) {
        float[] v = RayTriangleMath.unpackQuadVerts(quadVerts48);
        Vector3fc p0 = new Vector3f(v[0], v[1], v[2]);
        Vector3fc p1 = new Vector3f(v[3], v[4], v[5]);
        Vector3fc p2 = new Vector3f(v[6], v[7], v[8]);
        Vector3fc p3 = new Vector3f(v[9], v[10], v[11]);
        Vec3 normal = RayTriangleMath.computeNormal(p0, p1, p2);
        return new GraffitiLayerData(
                cacheKey, drawingId, seq, authorUuid, authorName,
                blockPos.immutable(), surfaceId, face,
                p0, p1, p2, p3, normal,
                width, height, blockHash, pixelsArgb, revision);
    }

    public byte[] packQuadVerts48() {
        return RayTriangleMath.packQuadVerts(p0, p1, p2, p3);
    }
}
