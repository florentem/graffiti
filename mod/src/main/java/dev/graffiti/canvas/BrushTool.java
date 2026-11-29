package dev.graffiti.canvas;

import dev.graffiti.i18n.GraffitiText;
import net.minecraft.resources.Identifier;

/**
 * Инструменты рисования на перспективном холсте граффити (Этап 4):
 * круглая кисть, квадратная кисть, ластик, пипетка и заливка замкнутых контуров.
 */
public enum BrushTool {
    ROUND_BRUSH("graffiti.tool.round_brush", true, Identifier.fromNamespaceAndPath("graffiti", "textures/gui/tool_round_brush.png")),
    SQUARE_BRUSH("graffiti.tool.square_brush", true, Identifier.fromNamespaceAndPath("graffiti", "textures/gui/tool_square_brush.png")),
    ERASER("graffiti.tool.eraser", true, Identifier.fromNamespaceAndPath("graffiti", "textures/gui/tool_eraser.png")),
    EYEDROPPER("graffiti.tool.eyedropper", false, Identifier.fromNamespaceAndPath("graffiti", "textures/gui/tool_eyedropper.png")),
    FILL("graffiti.tool.fill", false, Identifier.fromNamespaceAndPath("graffiti", "textures/gui/tool_fill.png"));

    private final String translationKey;
    private final boolean usesRadius;
    private final Identifier iconTexture;

    BrushTool(String translationKey, boolean usesRadius, Identifier iconTexture) {
        this.translationKey = translationKey;
        this.usesRadius = usesRadius;
        this.iconTexture = iconTexture;
    }

    public String translationKey() {
        return translationKey;
    }

    public String label() {
        return GraffitiText.tr(translationKey);
    }

    public boolean usesRadius() {
        return usesRadius;
    }

    public Identifier iconTexture() {
        return iconTexture;
    }
}
