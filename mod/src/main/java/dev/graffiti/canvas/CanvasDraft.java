package dev.graffiti.canvas;

import dev.graffiti.projection.GraffitiLayerData;
import dev.graffiti.selection.ScreenSelection;

import java.util.List;

/**
 * Подтверждённый 3D-спроецированный рисунок граффити (Этап 4-5):
 * содержит готовые текстурные слои по квадам 3D-моделей блоков для рендера в мире и отправки на Go-сервер.
 */
public record CanvasDraft(
        ScreenSelection selection,
        List<GraffitiLayerData> layers,
        int totalPaintedTexels,
        long createdAtMs) {

    public CanvasDraft {
        layers = List.copyOf(layers);
    }
}
