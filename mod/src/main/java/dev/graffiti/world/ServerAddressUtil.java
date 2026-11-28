package dev.graffiti.world;

import java.util.Locale;

/**
 * Нормализация адресов серверов Minecraft для отображения на клиенте
 * (повторяет правила internal/mirrors/normalize.go на Go-сервере).
 */
public final class ServerAddressUtil {
    public static final int DEFAULT_PORT = 25565;

    private ServerAddressUtil() {
    }

    /**
     * Приводит сырой адрес подключения к каноническому виду host:port (lowercase, без хвостовой точки, с дефолтным :25565).
     */
    public static String normalizeForDisplay(String rawAddress) {
        if (rawAddress == null) {
            return "";
        }
        String trimmed = rawAddress.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            return "";
        }

        String host;
        int port = DEFAULT_PORT;

        if (trimmed.startsWith("[")) {
            int close = trimmed.indexOf(']');
            if (close < 0) {
                return trimmed;
            }
            host = trimmed.substring(1, close);
            String rest = trimmed.substring(close + 1);
            if (rest.startsWith(":")) {
                port = parsePortOrDefault(rest.substring(1));
            }
        } else {
            int firstColon = trimmed.indexOf(':');
            int lastColon = trimmed.lastIndexOf(':');
            if (firstColon > 0 && firstColon == lastColon) {
                host = trimmed.substring(0, firstColon);
                port = parsePortOrDefault(trimmed.substring(firstColon + 1));
            } else {
                // Имя хоста без порта или голый IPv6-литерал без квадратных скобок.
                host = trimmed;
            }
        }

        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.isEmpty()) {
            return "";
        }
        if (host.indexOf(':') >= 0) {
            return "[" + host + "]:" + port;
        }
        return host + ":" + port;
    }

    private static int parsePortOrDefault(String portStr) {
        try {
            int parsed = Integer.parseInt(portStr);
            if (parsed >= 1 && parsed <= 65535) {
                return parsed;
            }
        } catch (NumberFormatException ignored) {
        }
        return DEFAULT_PORT;
    }
}
