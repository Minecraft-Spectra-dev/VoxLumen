package dev.voxlumen;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.util.Util;

/** The initial reload has finished, so the regular texture manager can load
 * the atlas on first use. A warm start never requests it. */
public final class LoadingSplash {
    private static final Identifier ATLAS = Identifier.fromNamespaceAndPath("voxlumen", "textures/gui/loading.png");
    private static final int WIDTH = 2048, HEIGHT = 512;
    private static final int GLYPH_WIDTH = 42, ADVANCE = 30;
    private final int labelU;
    private final long start = Util.getMillis();

    public LoadingSplash(String language) {
        labelU = "zh_cn".equals(language) ? 512 : 1024;
    }

    static float motion(long ms) {
        float remaining = 1 - Math.clamp((ms - 3000) / 1600f, 0f, 1f);
        return 1 - remaining * remaining;
    }

    static float lettering(long ms) {
        return Math.clamp((ms - 4100) / 800f, 0f, 1f);
    }

    public void draw(GuiGraphicsExtractor g) {
        long elapsed = Util.getMillis() - start;
        float scale = Math.min(g.guiWidth() * .76f, g.guiHeight()) / WIDTH;
        if (scale <= 0) return;
        g.nextStratum();
        g.fill(0, 0, g.guiWidth(), g.guiHeight(), 0xff000000);
        var pose = g.pose();
        pose.pushMatrix();
        try {
            pose.translate(g.guiWidth() * .5f, g.guiHeight() * .5f);
            pose.scale(scale);
            float offset = -768 * motion(elapsed);
            pose.translate(offset, 0);
            sprite(g, -256, -256, 0, 0, 512, 512, -1);
            pose.translate(-offset, 0);
            float letters = lettering(elapsed);
            if (letters > 0) {
                g.blit(GuiPipeline.TEXTURED, ATLAS, -428, -121, 512, 0, 1452, 242, 1536, 256,
                        WIDTH, HEIGHT, ARGB.white(letters));
            }
            pose.translate(0, g.guiHeight() * .325f / scale);
            drawProgress(g, Pipelines.prepared(), Pipelines.PROGRAMS.size());
        } finally {
            pose.popMatrix();
        }
    }

    private void drawProgress(GuiGraphicsExtractor g, int done, int total) {
        float fraction = (float) done / total;
        sprite(g, -1024, -98, labelU, 256, 512, 64, -1);
        int percent = 1024 - GLYPH_WIDTH;
        number(g, Math.round(fraction * 100), percent - 4, -1);
        glyph(g, 11, percent, -1);
        int muted = ARGB.white(.65f);
        int slash = number(g, total, percent - 3 * ADVANCE - 44, muted) - ADVANCE;
        glyph(g, 10, slash, muted);
        number(g, done, slash, muted);
        g.fill(-1024, -5, 1024, 5, 0xff293337);
        int filled = Math.round(WIDTH * fraction);
        if (filled > 0) g.fill(-1024, -5, -1024 + filled, 5, 0xff40e2e5);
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
        g.blit(GuiPipeline.TEXTURED, ATLAS, x, y, u, v, w, h, w, h, WIDTH, HEIGHT, color);
    }
}
