package dev.graffiti.world;

import org.junit.jupiter.api.Test;

import java.util.BitSet;

import static org.junit.jupiter.api.Assertions.*;

class ChunkFingerprinterTest {
    @Test
    void returnsLowEntropySentinelForEmptyOrUniformChunks() {
        int totalBits = 24 * 4096;
        BitSet empty = new BitSet(totalBits);
        assertEquals(ChunkFingerprinter.INVALID_OR_LOW_ENTROPY, ChunkFingerprinter.hashBitSet(empty, totalBits));

        BitSet tiny = new BitSet(totalBits);
        for (int i = 0; i < 32; i++) {
            tiny.set(i * 17);
        }
        assertEquals(ChunkFingerprinter.INVALID_OR_LOW_ENTROPY, ChunkFingerprinter.hashBitSet(tiny, totalBits));

        BitSet almostSolid = new BitSet(totalBits);
        almostSolid.set(0, totalBits);
        almostSolid.clear(0, 10);
        assertEquals(ChunkFingerprinter.INVALID_OR_LOW_ENTROPY, ChunkFingerprinter.hashBitSet(almostSolid, totalBits));
    }

    @Test
    void hashesTerrainDeterministicallyAndDistinguishesChunks() {
        int totalBits = 24 * 4096;
        BitSet a = new BitSet(totalBits);
        BitSet b = new BitSet(totalBits);
        for (int i = 0; i < 2000; i++) {
            a.set(i * 3);
            b.set(i * 3 + (i % 2));
        }

        long hashA1 = ChunkFingerprinter.hashBitSet(a, totalBits);
        long hashA2 = ChunkFingerprinter.hashBitSet(a, totalBits);
        long hashB = ChunkFingerprinter.hashBitSet(b, totalBits);

        assertNotEquals(0L, hashA1);
        assertNotEquals(ChunkFingerprinter.INVALID_OR_LOW_ENTROPY, hashA1);
        assertEquals(hashA1, hashA2);
        assertNotEquals(hashA1, hashB);
    }

    @Test
    void treatsBareSuperflatAsLowEntropyButHashesBuiltSuperflatChunks() {
        int totalBits = 24 * 4096;
        // 4 полностью заполненных горизонтальных слоя (bedrock + 2 dirt + grass = 1024 блока).
        BitSet bareFlat = new BitSet(totalBits);
        bareFlat.set(0, 4 * 256);
        assertEquals(ChunkFingerprinter.INVALID_OR_LOW_ENTROPY, ChunkFingerprinter.hashBitSet(bareFlat, totalBits));

        // Стоит поставить хотя бы один блок/деталь на поверхности — чанк становится уникальным.
        BitSet builtFlat = (BitSet) bareFlat.clone();
        builtFlat.set(4 * 256 + 17);
        long hash = ChunkFingerprinter.hashBitSet(builtFlat, totalBits);
        assertNotEquals(0L, hash);
        assertNotEquals(ChunkFingerprinter.INVALID_OR_LOW_ENTROPY, hash);
    }
}
