package dev.voxlumen;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.renderer.texture.*;
import net.minecraft.client.resources.metadata.texture.TextureMetadataSection;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ReloadInstance;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.ARGB;
import net.minecraft.util.Util;

import java.io.IOException;

/** Initial load only. The first frame precedes both font and language reloads. */
public final class LoadingSplash {
    private static final Identifier ATLAS = Identifier.fromNamespaceAndPath("voxlumen", "textures/gui/loading.png");
    private static final int WIDTH = 2048, HEIGHT = 512;
    private static final int GLYPH_WIDTH = 42, ADVANCE = 30;
    private static final int HOLD_MS = 3000, SLIDE_MS = 1600, FADE_MS = 800;
    private static final int LETTERS_MS = HOLD_MS + SLIDE_MS - 500;
    private static final int INTRO_MS = LETTERS_MS + FADE_MS;
    // Label rows in loading.png, in both language columns.
    enum Stage { COMPILING, READY, LOADING, DEFERRED }
    private final int labelU;
    private long start = -1;

    public LoadingSplash(String language) {
        labelU = "zh_cn".equals(language) ? 512 : 1024;
    }

    public static void register(TextureManager textures) {
        textures.registerProvider(ATLAS, new TextureProvider2d() {
            @Override public TextureContents prepareState(ResourceManager manager, Identifier id) throws IOException {
                // The vanilla logo provider looks only in the base game pack.
                try (var stream = LoadingSplash.class.getResourceAsStream("/assets/voxlumen/" + id.getPath())) {
                    if (stream == null) throw new IOException("Missing " + id);
                    return new TextureContents(NativeImage.read(stream),
                            new TextureMetadataSection(true, true, MipmapStrategy.AUTO, 1f));
                }
            }
        });
    }

    static float motion(long ms) {
        float remaining = 1f - Math.clamp((ms - HOLD_MS) / (float) SLIDE_MS, 0f, 1f);
        return 1f - remaining * remaining;
    }

    static float lettering(long ms) {
        // Start fading in once the moving icon has cleared the wordmark.
        return Math.clamp((ms - LETTERS_MS) / (float) FADE_MS, 0f, 1f);
    }

    // Vanilla fades the progress bar from 0 to 1, then the logo and background from 1 to 2.
    // Let fast reloads finish normally while the intro is still playing.
    public float fadeOut(float vanilla) {
        return start < 0 ? vanilla : fadeOut(vanilla, Util.getMillis() - start);
    }

    static float fadeOut(float vanilla, long elapsed) {
        return Math.min(vanilla, Math.max(0f, (elapsed - INTRO_MS) / 500f));
    }

    static Stage stage(boolean pending, int done, int total) {
        if (done == total) return Stage.READY;
        if (pending) return Stage.COMPILING;
        return done > 0 ? Stage.DEFERRED : Stage.LOADING;
    }

    public void draw(GuiGraphicsExtractor g, ReloadInstance reload, float fadeOut) {
        long now = Util.getMillis();
        if (start < 0) start = now;
        long elapsed = now - start;
        float opacity = Math.clamp(2f - fadeOut, 0f, 1f);
        float scale = Math.min(g.guiWidth() * .76f, g.guiHeight()) / WIDTH;
        if (opacity <= 0 || scale <= 0) return;
        var pose = g.pose();
        pose.pushMatrix();
        try {
            pose.translate(g.guiWidth() * .5f, g.guiHeight() * .5f);
            pose.scale(scale);
            // Use sub-GUI-pixel translation even at high GUI scales.
            pose.pushMatrix();
            pose.translate(-768f * motion(elapsed), 0);
            sprite(g, -256, -256, 0, 0, 512, 512, ARGB.white(opacity));
            pose.popMatrix();
            float letters = lettering(elapsed);
            if (letters > 0) sprite(g, -428, -121, 512, 0, 1452, 242, 1536, 256, ARGB.white(opacity * letters));

            if (fadeOut >= 1f) return;
            pose.translate(0, g.guiHeight() * .325f / scale);
            drawProgress(g, reload, Math.clamp(1f - fadeOut, 0f, 1f));
        } finally {
            pose.popMatrix();
        }
    }

    private void drawProgress(GuiGraphicsExtractor g, ReloadInstance reload, float opacity) {
        boolean compiling = Pipelines.pending();
        int done = Pipelines.prepared(), total = Pipelines.PROGRAMS.size();
        Stage state = stage(compiling, done, total);
        float fraction = state == Stage.LOADING ? reload.getActualProgress() : (float) done / total;
        fraction = Float.isFinite(fraction) ? Math.clamp(fraction, 0f, 1f) : 0;
        int white = ARGB.white(opacity);
        sprite(g, -1024, -98, labelU, 256 + state.ordinal() * 64, 512, 64, white);
        int percent = WIDTH / 2 - GLYPH_WIDTH;
        number(g, Math.round(fraction * 100), percent - 4, white);
        glyph(g, 11, percent, white);
        if (state != Stage.LOADING) {
            int muted = ARGB.white(opacity * .65f);
            // Reserve all three percentage digits so the counter never jumps.
            int slash = number(g, total, percent - 3 * ADVANCE - 44, muted) - ADVANCE;
            glyph(g, 10, slash, muted);
            number(g, done, slash, muted);
        }
        g.fill(-1024, -5, 1024, 5, ARGB.color(opacity, 0x293337));
        int filled = Math.round(WIDTH * fraction);
        if (filled > 0) g.fill(-1024, -5, -1024 + filled, 5, ARGB.color(opacity, 0x40E2E5));
    }

    private static int number(GuiGraphicsExtractor g, int value, int right, int color) {
        do {
            right -= ADVANCE;
            glyph(g, value % 10, right, color);
            value /= 10;
        } while (value > 0);
        return right;
    }

    private static void glyph(GuiGraphicsExtractor g, int index, int x, int color) {
        sprite(g, x, -98, 1536 + index * GLYPH_WIDTH, 256, GLYPH_WIDTH, 64, color);
    }

    private static void sprite(GuiGraphicsExtractor g, int x, int y, int u, int v, int w, int h, int color) {
        sprite(g, x, y, u, v, w, h, w, h, color);
    }

    private static void sprite(GuiGraphicsExtractor g, int x, int y, int u, int v, int w, int h, int sw, int sh, int color) {
        g.blit(GuiPipeline.TEXTURED, ATLAS, x, y, u, v, w, h, sw, sh, WIDTH, HEIGHT, color);
    }
}
