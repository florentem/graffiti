package dev.graffiti.selection;

import dev.graffiti.camera.FrozenCameraSnapshot;
import dev.graffiti.raycast.ModelRaycaster;

/**
 * Снимок подтверждённой экранной области выделения и замороженной перспективы камеры
 * (передаётся на этап 4 рисования и этап 5 проекции на текстуры моделей).
 */
public record ScreenSelection(
        FrozenCameraSnapshot cameraSnapshot,
        FrozenCameraSnapshot.NormalizedWindow window,
        ModelRaycaster.WindowCoverageSummary coverage,
        int capturedGuiWidth,
        int capturedGuiHeight) {

    public int pixelWidth(int guiWidth) {
        return Math.max(1, (int) Math.round(window.width() * guiWidth));
    }

    public int pixelHeight(int guiHeight) {
        return Math.max(1, (int) Math.round(window.height() * guiHeight));
    }
}
