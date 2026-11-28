package dev.graffiti.selection;

import dev.graffiti.camera.CameraFreezeController;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;

/**
 * Подавляет стандартную чёрную обводку блока при замороженной камере,
 * сохраняя чистый 3D-вид без технических плоскостей и сеток во время выделения и рисования.
 */
public final class SelectionRenderer {
    public SelectionRenderer(SelectionController controller) {
    }

    public void registerEvents() {
        LevelRenderEvents.BEFORE_BLOCK_OUTLINE.register((context, outlineState) -> !CameraFreezeController.isFrozen());
    }
}
