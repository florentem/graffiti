package dev.graffiti.world;

import com.google.common.hash.Hashing;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.BitSet;

/**
 * Вычисляет компактный 64-битный отпечаток геометрии чанка (по логике Bobby:
 * битовая маска непрозрачности blockState.canOcclude() -> FarmHash64).
 *
 * Значения 0L и 1L зарезервированы под пустые / низкоэнтропийные чанки
 * и игнорируются сервером при сравнении миров.
 */
public final class ChunkFingerprinter {
    public static final long INVALID_OR_LOW_ENTROPY = 1L;
    private static final int BLOCKS_PER_SECTION = 16 * 16 * 16;
    private static final int LAYER_BITS = 16 * 16;
    private static final int MIN_ENTROPY_BLOCKS = 64;

    private ChunkFingerprinter() {
    }

    /**
     * Вычисляет 64-битный отпечаток загруженного клиентского чанка.
     */
    @SuppressWarnings("UnstableApiUsage")
    public static long fingerprint(LevelChunk chunk) {
        if (chunk == null) {
            return INVALID_OR_LOW_ENTROPY;
        }
        LevelChunkSection[] sections = chunk.getSections();
        if (sections == null || sections.length == 0) {
            return INVALID_OR_LOW_ENTROPY;
        }

        int totalBits = sections.length * BLOCKS_PER_SECTION;
        BitSet bits = new BitSet(totalBits);
        int bitIndex = 0;

        for (LevelChunkSection section : sections) {
            if (section == null || section.hasOnlyAir()) {
                bitIndex += BLOCKS_PER_SECTION;
                continue;
            }
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState state = section.getBlockState(x, y, z);
                        if (state.canOcclude()) {
                            bits.set(bitIndex);
                        }
                        bitIndex++;
                    }
                }
            }
        }

        return hashBitSet(bits, totalBits);
    }

    /**
     * Чистая функция хеширования битовой маски чанка (выделена для unit-тестов).
     */
    @SuppressWarnings("UnstableApiUsage")
    public static long hashBitSet(BitSet bits, int totalBits) {
        int setCount = bits.cardinality();
        if (setCount < MIN_ENTROPY_BLOCKS || (totalBits - setCount) < MIN_ENTROPY_BLOCKS) {
            return INVALID_OR_LOW_ENTROPY;
        }
        if (isHorizontallyUniform(bits, totalBits)) {
            return INVALID_OR_LOW_ENTROPY;
        }
        byte[] raw = bits.toByteArray();
        if (raw.length == 0) {
            return INVALID_OR_LOW_ENTROPY;
        }
        long hash = Hashing.farmHashFingerprint64().hashBytes(raw).asLong();
        if (hash == 0L || hash == INVALID_OR_LOW_ENTROPY) {
            return 2L;
        }
        return hash;
    }

    /**
     * Проверяет, являются ли все 256 вертикальных колонок чанка идентичными (типичный голый суперфлат).
     * В обходе (y -> z -> x) каждый горизонтальный срез высоты занимает ровно 256 подряд идущих битов.
     */
    private static boolean isHorizontallyUniform(BitSet bits, int totalBits) {
        if (totalBits <= 0 || totalBits % LAYER_BITS != 0) {
            return false;
        }
        for (int start = 0; start < totalBits; start += LAYER_BITS) {
            int end = start + LAYER_BITS;
            int nextSet = bits.nextSetBit(start);
            boolean allAir = (nextSet < 0 || nextSet >= end);
            if (allAir) {
                continue;
            }
            int nextClear = bits.nextClearBit(start);
            boolean allSolid = (nextClear >= end);
            if (!allSolid) {
                return false;
            }
        }
        return true;
    }
}
