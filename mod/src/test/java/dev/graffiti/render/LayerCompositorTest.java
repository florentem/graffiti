package dev.graffiti.render;

import dev.graffiti.projection.GraffitiLayerData;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LayerCompositorTest {
    private static final int RED = 0xFFFF0000;
    private static final int BLUE = 0xFF0000FF;
    private static final int CLEAR = 0x00000000;

    private static GraffitiLayerData layer(int w, int h, int... pixels) {
        return new GraffitiLayerData("k", 1, 1, "a", BlockPos.ZERO, 0, 0,
                new Vector3f(), new Vector3f(), new Vector3f(), new Vector3f(), new Vec3(0, 0, 1),
                w, h, 0L, pixels, 1L);
    }

    @Test
    void upperOpaquePixelsWinAndTransparentOnesKeepLowerLayer() {
        GraffitiLayerData bottom = layer(2, 1, RED, RED);
        GraffitiLayerData top = layer(2, 1, CLEAR, BLUE);
        assertArrayEquals(new int[]{RED, BLUE}, LayerCompositor.composite(List.of(bottom, top), 2, 1));
        assertArrayEquals(new int[]{RED, RED}, LayerCompositor.composite(List.of(top, bottom), 2, 1));
    }

    @Test
    void smallerLayerIsUpscaledWithNearestNeighbour() {
        GraffitiLayerData big = layer(4, 1, RED, RED, RED, RED);
        GraffitiLayerData small = layer(2, 1, BLUE, CLEAR);
        List<GraffitiLayerData> stack = List.of(big, small);
        assertEquals(4, LayerCompositor.compositeWidth(stack));
        assertEquals(1, LayerCompositor.compositeHeight(stack));
        assertArrayEquals(new int[]{BLUE, BLUE, RED, RED}, LayerCompositor.composite(stack, 4, 1));
    }

    @Test
    void emptyStackGivesTransparentImage() {
        assertArrayEquals(new int[]{CLEAR, CLEAR}, LayerCompositor.composite(List.of(), 2, 1));
    }
}
