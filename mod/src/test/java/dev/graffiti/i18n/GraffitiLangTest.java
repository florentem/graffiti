package dev.graffiti.i18n;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class GraffitiLangTest {
    private static final Pattern CYRILLIC = Pattern.compile("[\\p{IsCyrillic}]");
    private static final Pattern TRANSLATABLE_LITERAL =
            Pattern.compile("(?:Component\\.translatable|GraffitiText\\.tr)\\s*\\(\\s*\"(graffiti\\.[a-z0-9_.]+)\"");

    @Test
    void englishAndRussianLocalesHaveIdenticalKeysAndCleanScripts() throws IOException {
        Map<String, String> en = loadLang("/assets/graffiti/lang/en_us.json");
        Map<String, String> ru = loadLang("/assets/graffiti/lang/ru_ru.json");

        assertFalse(en.isEmpty());
        assertEquals(en.keySet(), ru.keySet(), "en_us.json and ru_ru.json must define identical keys");

        for (Map.Entry<String, String> e : en.entrySet()) {
            assertFalse(e.getValue().isBlank(), "Blank en_us value for key " + e.getKey());
            assertFalse(CYRILLIC.matcher(e.getValue()).find(),
                    "Cyrillic characters found in en_us value for key " + e.getKey());
        }
        for (Map.Entry<String, String> e : ru.entrySet()) {
            assertFalse(e.getValue().isBlank(), "Blank ru_ru value for key " + e.getKey());
        }
    }

    @Test
    void allTranslatableKeyLiteralsExistInLocales() throws IOException {
        Map<String, String> en = loadLang("/assets/graffiti/lang/en_us.json");
        Path mainSrc = Path.of("src/main/java");
        assertTrue(Files.isDirectory(mainSrc), "Expected src/main/java directory");
        try (Stream<Path> files = Files.walk(mainSrc)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String content = Files.readString(p, StandardCharsets.UTF_8);
                Matcher m = TRANSLATABLE_LITERAL.matcher(content);
                while (m.find()) {
                    String key = m.group(1);
                    assertTrue(en.containsKey(key), "Missing translation key '" + key + "' referenced in " + p);
                }
            }
        }
    }

    private static Map<String, String> loadLang(String resourcePath) throws IOException {
        Type mapType = new TypeToken<Map<String, String>>() {}.getType();
        try (InputStream is = GraffitiLangTest.class.getResourceAsStream(resourcePath)) {
            assertNotNull(is, "Missing lang resource: " + resourcePath);
            try (InputStreamReader reader = new InputStreamReader(is, StandardCharsets.UTF_8)) {
                return new Gson().fromJson(reader, mapType);
            }
        }
    }
}
