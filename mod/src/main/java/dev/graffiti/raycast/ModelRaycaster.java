package dev.graffiti.raycast;

import dev.graffiti.camera.FrozenCameraSnapshot;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Попиксельный 3D-рейкастер по видимым текселям текстур BakedQuad-моделей блоков и BlockEntity.
 * Работает для любых неровных моделей (полублоки, ступеньки, ограды, решётки, люки, листва,
 * черепа/головы, сундуки, знамёна, таблички) и прозрачных участков текстур: лучи проходят насквозь.
 */
public final class ModelRaycaster {
    public record TexelHit(
            BlockPos pos,
            int surfaceId,
            Direction face,
            int texelX,
            int texelY,
            int spriteWidth,
            int spriteHeight,
            float quadU,
            float quadV,
            Vec3 worldHitPos,
            double distance,
            Vector3fc p0,
            Vector3fc p1,
            Vector3fc p2,
            Vector3fc p3,
            BakedModelCache.ModelSurface modelSurface) {
    }

    public record UniqueSurfaceKey(long packedPos, int surfaceId) {
    }

    public record HighlightSurface(
            BlockPos pos,
            int surfaceId,
            Vector3fc p0,
            Vector3fc p1,
            Vector3fc p2,
            Vector3fc p3) {
    }

    public record WindowCoverageSummary(
            int totalSampleRays,
            int hitRays,
            int uniqueBlocks,
            int uniqueSurfaces,
            List<HighlightSurface> surfacesToHighlight) {
        public int coveragePercent() {
            return totalSampleRays > 0 ? Math.round((hitRays * 100.0f) / totalSampleRays) : 0;
        }
    }

    public interface BlockSurfaceLookup {
        /**
         * Возвращает видимые поверхности блока в (bx, by, bz).
         * Если onlyIfHasOffset == true и у блока нет смещения (hasOffsetFunction() == false), возвращает null.
         */
        List<BakedModelCache.ModelSurface> getSurfaces(int bx, int by, int bz, boolean onlyIfHasOffset);
    }

    private ModelRaycaster() {
    }

    /**
     * Ищет ближайший непрозрачный видимый тексель модели блока на луче (origin, dir) до maxDistance.
     */
    public static TexelHit raycastVisibleTexel(
            Minecraft client,
            ClientLevel level,
            Vec3 origin,
            Vec3 dir,
            double maxDistance) {
        if (client == null || level == null || maxDistance <= 0.0) {
            return null;
        }
        final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
        return raycastVisibleTexel(client, origin, dir, maxDistance, (bx, by, bz, onlyIfSpecialNeighbor) -> {
            mutablePos.set(bx, by, bz);
            BlockState state = level.getBlockState(mutablePos);
            if (!BakedModelCache.isRenderableBlockState(state)) {
                return onlyIfSpecialNeighbor ? null : List.of();
            }
            if (onlyIfSpecialNeighbor && !state.hasOffsetFunction() && !state.hasBlockEntity()) {
                return null;
            }
            return BakedModelCache.getVisibleModelSurfaces(client, level, mutablePos, state);
        });
    }

    /**
     * Проверяемая версия 3D-рейкаста с произвольным источником геометрии блоков.
     */
    public static TexelHit raycastVisibleTexel(
            Vec3 origin,
            Vec3 dir,
            double maxDistance,
            BlockSurfaceLookup lookup) {
        return raycastVisibleTexel(null, origin, dir, maxDistance, lookup);
    }

    private static TexelHit raycastVisibleTexel(
            Minecraft client,
            Vec3 origin,
            Vec3 dir,
            double maxDistance,
            BlockSurfaceLookup lookup) {
        if (origin == null || dir == null || lookup == null || maxDistance <= 0.0) {
            return null;
        }
        double len = dir.length();
        if (len < 1e-9) {
            return null;
        }
        double dx = dir.x / len;
        double dy = dir.y / len;
        double dz = dir.z / len;
        Vec3 unitDir = new Vec3(dx, dy, dz);

        final TexelHit[] best = new TexelHit[1];
        final LongOpenHashSet testedBlocks = new LongOpenHashSet(16);
        final LongOpenHashSet checkedNeighborOffsets = new LongOpenHashSet(32);

        RayTriangleMath.traverseVoxels(origin, unitDir, maxDistance, (bx, by, bz, tEnter, tExit) -> {
            if (best[0] != null && tEnter > best[0].distance() + 0.35) {
                return false;
            }
            long selfKey = BlockPos.asLong(bx, by, bz);
            if (testedBlocks.add(selfKey)) {
                List<BakedModelCache.ModelSurface> selfSurfaces = lookup.getSurfaces(bx, by, bz, false);
                if (selfSurfaces != null && !selfSurfaces.isEmpty()) {
                    testSurfaces(client, bx, by, bz, selfSurfaces, origin, dx, dy, dz, maxDistance, best);
                }
            }

            // Блоки со смещением (трава, цветы, капельники) и некоторые BlockEntity (знамёна) могут выходить за пределы [0..1]^3.
            double enterX = origin.x + dx * tEnter - bx;
            double enterY = origin.y + dy * tEnter - by;
            double enterZ = origin.z + dz * tEnter - bz;
            double exitX = origin.x + dx * tExit - bx;
            double exitY = origin.y + dy * tExit - by;
            double exitZ = origin.z + dz * tExit - bz;
            double minLX = Math.min(enterX, exitX);
            double maxLX = Math.max(enterX, exitX);
            double minLY = Math.min(enterY, exitY);
            double maxLY = Math.max(enterY, exitY);
            double minLZ = Math.min(enterZ, exitZ);
            double maxLZ = Math.max(enterZ, exitZ);

            for (int odx = -1; odx <= 1; odx++) {
                if ((odx == -1 && minLX > 0.35) || (odx == 1 && maxLX < 0.65)) {
                    continue;
                }
                for (int ody = -1; ody <= 1; ody++) {
                    if ((ody == -1 && minLY > 0.35) || (ody == 1 && maxLY < 0.65)) {
                        continue;
                    }
                    for (int odz = -1; odz <= 1; odz++) {
                        if (odx == 0 && ody == 0 && odz == 0) {
                            continue;
                        }
                        if ((odz == -1 && minLZ > 0.35) || (odz == 1 && maxLZ < 0.65)) {
                            continue;
                        }
                        int nbx = bx + odx;
                        int nby = by + ody;
                        int nbz = bz + odz;
                        long nKey = BlockPos.asLong(nbx, nby, nbz);
                        if (testedBlocks.contains(nKey) || !checkedNeighborOffsets.add(nKey)) {
                            continue;
                        }
                        List<BakedModelCache.ModelSurface> nSurfaces = lookup.getSurfaces(nbx, nby, nbz, true);
                        if (nSurfaces != null) {
                            testedBlocks.add(nKey);
                            if (!nSurfaces.isEmpty()) {
                                testSurfaces(client, nbx, nby, nbz, nSurfaces, origin, dx, dy, dz, maxDistance, best);
                            }
                        }
                    }
                }
            }
            return true;
        });

        return best[0];
    }

    private static void testSurfaces(
            Minecraft client,
            int bx,
            int by,
            int bz,
            List<BakedModelCache.ModelSurface> surfaces,
            Vec3 origin,
            double dx,
            double dy,
            double dz,
            double maxDistance,
            TexelHit[] best) {
        double localOx = origin.x - bx;
        double localOy = origin.y - by;
        double localOz = origin.z - bz;
        double limitT = best[0] != null ? best[0].distance() : maxDistance;

        for (BakedModelCache.ModelSurface s : surfaces) {
            RayTriangleMath.QuadHit qHit = RayTriangleMath.intersectFrontQuad(
                    localOx, localOy, localOz,
                    dx, dy, dz,
                    s.p0(), s.p1(), s.p2(), s.p3(),
                    s.u0(), s.v0(), s.u1(), s.v1(), s.u2(), s.v2(), s.u3(), s.v3(),
                    limitT);
            if (qHit == null || qHit.distance() >= limitT) {
                continue;
            }

            if (TexturePixelLookup.isTransparent(client, s, qHit.uAtlas(), qHit.vAtlas())) {
                // Прозрачный пиксель текстуры модели пропускаем — луч летит дальше.
                continue;
            }
            int tx = TexturePixelLookup.toTexelX(s, qHit.uAtlas());
            int ty = TexturePixelLookup.toTexelY(s, qHit.vAtlas());

            limitT = qHit.distance();
            Vec3 worldHit = new Vec3(
                    origin.x + dx * limitT,
                    origin.y + dy * limitT,
                    origin.z + dz * limitT);
            Direction approxFace = s.cullDirection() != null
                    ? s.cullDirection()
                    : approximateDirection(s.p0(), s.p1(), s.p2());

            best[0] = new TexelHit(
                    new BlockPos(bx, by, bz),
                    s.surfaceId(),
                    approxFace,
                    tx,
                    ty,
                    s.spriteWidth(),
                    s.spriteHeight(),
                    qHit.quadU(),
                    qHit.quadV(),
                    worldHit,
                    limitT,
                    s.p0(),
                    s.p1(),
                    s.p2(),
                    s.p3(),
                    s);
        }
    }

    /**
     * Вычисляет цвет ARGB видимого текселя блока на луче (с учётом tint листа/травы) для «Пипетки».
     * Возвращает null, если луч не попал в видимый непрозрачный пиксель модели.
     */
    public static Integer sampleVisibleTexelArgb(
            Minecraft client,
            ClientLevel level,
            Vec3 origin,
            Vec3 dir,
            double maxDistance) {
        if (client == null || level == null || maxDistance <= 0.0) {
            return null;
        }
        TexelHit hit = raycastVisibleTexel(client, level, origin, dir, maxDistance);
        return sampleHitTexelArgb(client, level, hit);
    }

    /**
     * Samples the block/BlockEntity sprite texel color at an already-resolved raycast hit without re-raycasting.
     */
    public static Integer sampleHitTexelArgb(
            Minecraft client,
            ClientLevel level,
            TexelHit hit) {
        if (client == null || level == null || hit == null) {
            return null;
        }
        BlockState state = level.getBlockState(hit.pos());
        List<BakedModelCache.ModelSurface> surfaces =
                BakedModelCache.getVisibleModelSurfaces(client, level, hit.pos(), state);
        for (BakedModelCache.ModelSurface s : surfaces) {
            if (s.surfaceId() != hit.surfaceId()) {
                continue;
            }
            return TexturePixelLookup.sampleOpaqueArgb(
                    client, level, hit.pos(), state, s, hit.texelX(), hit.texelY());
        }
        return null;
    }

    /**
     * Сэмплирует выбранное экранное окошко сеткой (gridSamples × gridSamples) лучей из замороженной камеры
     * и собирает все задетые видимые поверхности 3D-моделей блоков.
     */
    public static WindowCoverageSummary sampleWindowCoverage(
            Minecraft client,
            ClientLevel level,
            FrozenCameraSnapshot snapshot,
            FrozenCameraSnapshot.NormalizedWindow window,
            int gridSamples,
            double maxDistance,
            int maxHighlightSurfaces) {
        if (client == null || level == null || snapshot == null || window == null || gridSamples <= 0) {
            return new WindowCoverageSummary(0, 0, 0, 0, List.of());
        }

        int hitCount = 0;
        int totalRays = gridSamples * gridSamples;
        Map<Long, Boolean> uniqueBlocks = new LinkedHashMap<>();
        Map<UniqueSurfaceKey, HighlightSurface> uniqueSurfaces = new LinkedHashMap<>();

        for (int gy = 0; gy < gridSamples; gy++) {
            double v = window.top() + ((gy + 0.5) / gridSamples) * window.height();
            for (int gx = 0; gx < gridSamples; gx++) {
                double u = window.left() + ((gx + 0.5) / gridSamples) * window.width();
                Vec3 dir = snapshot.screenRay(u, v, null);
                TexelHit hit = raycastVisibleTexel(client, level, snapshot.position(), dir, maxDistance);
                if (hit == null) {
                    continue;
                }
                hitCount++;
                long packedPos = hit.pos().asLong();
                uniqueBlocks.put(packedPos, Boolean.TRUE);
                UniqueSurfaceKey sk = new UniqueSurfaceKey(packedPos, hit.surfaceId());
                if (!uniqueSurfaces.containsKey(sk) && uniqueSurfaces.size() < maxHighlightSurfaces) {
                    uniqueSurfaces.put(sk, new HighlightSurface(
                            hit.pos(), hit.surfaceId(), hit.p0(), hit.p1(), hit.p2(), hit.p3()));
                }
            }
        }

        return new WindowCoverageSummary(
                totalRays,
                hitCount,
                uniqueBlocks.size(),
                uniqueSurfaces.size(),
                List.copyOf(uniqueSurfaces.values()));
    }

    public static int atlasToTexel(float uv, float minUv, float maxUv, int spriteSize) {
        float span = maxUv - minUv;
        if (Math.abs(span) < 1e-7f || spriteSize <= 1) {
            return 0;
        }
        float norm = (uv - minUv) / span;
        int tex = (int) Math.floor(norm * spriteSize);
        return Math.max(0, Math.min(spriteSize - 1, tex));
    }

    private static Direction approximateDirection(Vector3fc p0, Vector3fc p1, Vector3fc p2) {
        float e1x = p1.x() - p0.x();
        float e1y = p1.y() - p0.y();
        float e1z = p1.z() - p0.z();
        float e2x = p2.x() - p0.x();
        float e2y = p2.y() - p0.y();
        float e2z = p2.z() - p0.z();
        float nx = e1y * e2z - e1z * e2y;
        float ny = e1z * e2x - e1x * e2z;
        float nz = e1x * e2y - e1y * e2x;
        float ax = Math.abs(nx);
        float ay = Math.abs(ny);
        float az = Math.abs(nz);
        if (ax >= ay && ax >= az) {
            return nx >= 0 ? Direction.EAST : Direction.WEST;
        }
        if (ay >= ax && ay >= az) {
            return ny >= 0 ? Direction.UP : Direction.DOWN;
        }
        return nz >= 0 ? Direction.SOUTH : Direction.NORTH;
    }
}
