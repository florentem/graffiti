package dev.graffiti.i18n;

import net.minecraft.client.resources.language.I18n;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/**
 * Утилита локализации строк интерфейса, чата и диагностик мода Graffiti через assets/graffiti/lang/*.json.
 */
public final class GraffitiText {
    private GraffitiText() {
    }

    public static MutableComponent component(String key, Object... args) {
        return Component.translatable(key, args);
    }

    public static String tr(String key, Object... args) {
        try {
            if (Language.getInstance().has(key)) {
                return Component.translatable(key, args).getString();
            }
            String resolved = I18n.get(key, args);
            if (resolved != null && !resolved.isEmpty() && !resolved.equals(key)) {
                return resolved;
            }
        } catch (Throwable ignored) {
        }
        return formatFallback(key, args);
    }

    private static String formatFallback(String key, Object... args) {
        if (args == null || args.length == 0) {
            return key;
        }
        StringBuilder sb = new StringBuilder(key);
        sb.append('[');
        for (int i = 0; i < args.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(args[i]);
        }
        sb.append(']');
        return sb.toString();
    }
}
