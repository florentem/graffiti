package dev.graffiti.ui;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.graffiti.canvas.BrushTool;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class UiIconsTest {
    @Test
    void allUiIconsAndBrushToolTexturesExistAs16x16PngsWithoutOrphans() throws Exception {
        Set<Identifier> referenced = new HashSet<>();

        for (BrushTool tool : BrushTool.values()) {
            referenced.add(tool.iconTexture());
        }
        for (Field f : UiIcons.class.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && f.getType() == Identifier.class) {
                referenced.add((Identifier) f.get(null));
            }
        }

        assertFalse(referenced.isEmpty());
        for (Identifier id : referenced) {
            String cp = "/assets/" + id.getNamespace() + "/" + id.getPath();
            BufferedImage img = readPngResource(cp);
            assertEquals(16, img.getWidth(), "Expected width 16 for " + cp);
            assertEquals(16, img.getHeight(), "Expected height 16 for " + cp);
        }

        Path guiDir = Path.of("src/main/resources/assets/graffiti/textures/gui");
        assertTrue(Files.isDirectory(guiDir), "Missing textures/gui directory");
        Set<String> referencedPaths = new HashSet<>();
        for (Identifier id : referenced) {
            referencedPaths.add(id.getPath());
        }
        try (Stream<Path> files = Files.list(guiDir)) {
            for (Path p : files.toList()) {
                String rel = "textures/gui/" + p.getFileName().toString();
                assertTrue(referencedPaths.contains(rel), "Unreferenced GUI texture: " + rel);
            }
        }
    }

    @Test
    void fabricModJsonReferencesExistingModIcon() throws IOException {
        try (InputStream is = UiIconsTest.class.getResourceAsStream("/fabric.mod.json")) {
            assertNotNull(is, "Missing /fabric.mod.json");
            JsonObject obj = JsonParser.parseReader(new InputStreamReader(is, StandardCharsets.UTF_8)).getAsJsonObject();
            assertTrue(obj.has("icon"), "fabric.mod.json must declare icon");
            assertEquals("MIT", obj.get("license").getAsString());
            assertTrue(obj.getAsJsonArray("authors").toString().contains("florentem"));
            assertFalse(obj.getAsJsonObject("contact").get("sources").getAsString().isBlank());
            assertTrue(Files.isRegularFile(Path.of("../LICENSE")), "Repository root LICENSE file must exist");
            String iconPath = "/" + obj.get("icon").getAsString();
            BufferedImage img = readPngResource(iconPath);
            assertEquals(img.getWidth(), img.getHeight(), "Mod icon should be square");
            assertTrue(img.getWidth() >= 64, "Mod icon should be high resolution");
        }
    }

    private static BufferedImage readPngResource(String classpath) throws IOException {
        try (InputStream is = UiIconsTest.class.getResourceAsStream(classpath)) {
            assertNotNull(is, "Missing classpath resource: " + classpath);
            BufferedImage img = ImageIO.read(is);
            assertNotNull(img, "Unreadable PNG resource: " + classpath);
            return img;
        }
    }
}
