package dev.graffiti.raycast;

import com.mojang.blaze3d.platform.NativeImage;
import dev.graffiti.mixin.SpriteContentsAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureContents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Единый поиск прозрачности и цвета пикселей как для атласных спрайтов (блоки, сундуки, знамёна, таблички),
 * так и для прямых текстур BlockEntity по Identifier (скины голов игроков, мобов и т.д.).
 */
public final class TexturePixelLookup {
    private static final class CachedDirectImage {
        final NativeImage image;

        CachedDirectImage(NativeImage image) {
            this.image = image;
        }
    }

    private static final CachedDirectImage MISSING = new CachedDirectImage(null);
    private static final int MAX_DIRECT_IMAGES = 256;
    private static final Map<Identifier, CachedDirectImage> LOADED_DIRECT_IMAGES = new ConcurrentHashMap<>();

    private TexturePixelLookup() {
    }

    public static void clear() {
        for (CachedDirectImage entry : LOADED_DIRECT_IMAGES.values()) {
            if (entry != null && entry.image != null && !entry.image.isClosed()) {
                entry.image.close();
            }
        }
        LOADED_DIRECT_IMAGES.clear();
    }

    public static int toTexelX(BakedModelCache.ModelSurface surface, float u) {
        if (surface.sprite() != null) {
            return ModelRaycaster.atlasToTexel(
                    u, surface.sprite().getU0(), surface.sprite().getU1(), surface.spriteWidth());
        }
        return ModelRaycaster.atlasToTexel(wrapUnitUv(u), 0.0f, 1.0f, surface.spriteWidth());
    }

    public static int toTexelY(BakedModelCache.ModelSurface surface, float v) {
        if (surface.sprite() != null) {
            return ModelRaycaster.atlasToTexel(
                    v, surface.sprite().getV0(), surface.sprite().getV1(), surface.spriteHeight());
        }
        return ModelRaycaster.atlasToTexel(wrapUnitUv(v), 0.0f, 1.0f, surface.spriteHeight());
    }

    public static boolean isTransparent(
            Minecraft client,
            BakedModelCache.ModelSurface surface,
            float u,
            float v) {
        int tx = toTexelX(surface, u);
        int ty = toTexelY(surface, v);
        if (surface.sprite() != null) {
            SpriteContents contents = surface.sprite().contents();
            return contents != null && contents.isTransparent(0, tx, ty);
        }
        if (surface.directTextureId() != null && client != null) {
            NativeImage img = resolveDirectImage(client, surface.directTextureId());
            if (img != null && !img.isClosed()) {
                int cx = Math.max(0, Math.min(img.getWidth() - 1, tx));
                int cy = Math.max(0, Math.min(img.getHeight() - 1, ty));
                return (img.getPixel(cx, cy) >>> 24) == 0;
            }
        }
        return false;
    }

    public static int[] getDirectTextureSize(Minecraft client, Identifier texId) {
        if (client == null || texId == null) {
            return new int[]{64, 64};
        }
        NativeImage img = resolveDirectImage(client, texId);
        if (img != null && !img.isClosed() && img.getWidth() > 0 && img.getHeight() > 0) {
            return new int[]{img.getWidth(), img.getHeight()};
        }
        return new int[]{64, 64};
    }

    public static Integer sampleOpaqueArgb(
            Minecraft client,
            ClientLevel level,
            BlockPos pos,
            BlockState state,
            BakedModelCache.ModelSurface surface,
            int texelX,
            int texelY) {
        NativeImage img = null;
        if (surface.sprite() != null) {
            SpriteContents contents = surface.sprite().contents();
            if (contents instanceof SpriteContentsAccessor accessor) {
                NativeImage[] mips = accessor.graffiti_getByMipLevel();
                if (mips != null && mips.length > 0) {
                    img = mips[0];
                }
                if (img == null || img.isClosed()) {
                    img = accessor.graffiti_getOriginalImage();
                }
            }
        } else if (surface.directTextureId() != null && client != null) {
            img = resolveDirectImage(client, surface.directTextureId());
        }

        if (img == null || img.isClosed()
                || texelX < 0 || texelX >= img.getWidth()
                || texelY < 0 || texelY >= img.getHeight()) {
            return null;
        }
        int argb = img.getPixel(texelX, texelY);
        if ((argb >>> 24) == 0) {
            return null;
        }
        if (surface.tintIndex() >= 0 && state != null && level != null && client != null) {
            BlockTintSource tintSource = client.getBlockColors().getTintSource(state, surface.tintIndex());
            if (tintSource != null) {
                int tint = tintSource.colorInWorld(state, level, pos);
                int r = (((argb >> 16) & 0xFF) * ((tint >> 16) & 0xFF)) / 255;
                int g = (((argb >> 8) & 0xFF) * ((tint >> 8) & 0xFF)) / 255;
                int b = ((argb & 0xFF) * (tint & 0xFF)) / 255;
                return 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        return 0xFF000000 | (argb & 0x00FFFFFF);
    }

    private static NativeImage resolveDirectImage(Minecraft client, Identifier texId) {
        if (client == null || texId == null) {
            return null;
        }
        AbstractTexture registered = client.getTextureManager().getTexture(texId);
        if (registered instanceof DynamicTexture dt) {
            NativeImage dynPixels = dt.getPixels();
            if (dynPixels != null && !dynPixels.isClosed()) {
                return dynPixels;
            }
        }

        CachedDirectImage cached = LOADED_DIRECT_IMAGES.get(texId);
        if (cached != null) {
            if (cached == MISSING) {
                return null;
            }
            if (cached.image != null && !cached.image.isClosed()) {
                return cached.image;
            }
        }

        try {
            TextureContents contents = TextureContents.load(client.getResourceManager(), texId);
            if (contents != null && contents.image() != null && !contents.image().isClosed()) {
                cacheDirectImage(texId, new CachedDirectImage(contents.image()));
                return contents.image();
            }
        } catch (Exception ignored) {
        }
        cacheDirectImage(texId, MISSING);
        return null;
    }

    private static void cacheDirectImage(Identifier texId, CachedDirectImage entry) {
        if (LOADED_DIRECT_IMAGES.size() >= MAX_DIRECT_IMAGES) {
            clear();
        }
        LOADED_DIRECT_IMAGES.put(texId, entry);
    }

    private static float wrapUnitUv(float uv) {
        if (uv >= 0.0f && uv <= 1.0f) {
            return uv;
        }
        double frac = uv - Math.floor(uv);
        return (float) (frac < 0.0 ? frac + 1.0 : frac);
    }
}
