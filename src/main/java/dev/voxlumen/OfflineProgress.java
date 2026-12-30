package dev.voxlumen;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/** Published by the renderer, extracted with the HUD so F1 also hides the progress bar. */
public record OfflineProgress(String phase, int passes, int target, boolean localOnly, long since) {
    private static volatile OfflineProgress current;
    private static boolean drawn;
    private static int screenshots;

    static void show(String phase, int passes, int target, boolean localOnly) {
        var previous = current;
        if (previous != null && phase.equals(previous.phase) && passes == previous.passes
                && target == previous.target && localOnly == previous.localOnly) return;
        current = new OfflineProgress(phase, passes, target, localOnly, System.nanoTime());
    }

    static void hide() { current = null; }
    public static OfflineProgress current() { return current; }

    // F2 normally reads the already composed target. Wait for one HUD extraction
    // without this layer, then let Minecraft save the image and notify the player.
    public static boolean deferScreenshot() {
        if (!drawn) return false;
        screenshots++;
        return true;
    }

    public static void beginExtraction() { drawn = false; }

    public static void afterRender(Minecraft mc) {
        if (drawn || screenshots == 0) return;
        int count = screenshots;
        screenshots = 0;
        for (int i = 0; i < count; i++) Screenshot.grab(mc, false);
    }

    float opacity(long now) {
        if (!phase.equals("done")) return 1;
        float t = Math.clamp((now - since - 1_000_000_000L) / 800_000_000f, 0f, 1f);
        return 1 - t * t * (3 - 2 * t);
    }

    private static int fade(int argb, float opacity) {
        return (Math.round((argb >>> 24) * opacity) << 24) | (argb & 0xffffff);
    }

    public void draw(GuiGraphicsExtractor g, Minecraft mc) {
        if (screenshots != 0 || mc.gui.hud.isHidden() || mc.gui.screen() != null || mc.gui.overlay() != null) return;
        float alpha = opacity(System.nanoTime());
        if (alpha < .01f) return;
        drawn = true;
        var font = mc.gui.hud.getFont();
        boolean failed = phase.equals("failed");
        String label = SettingsScreen.text("offline." + phase).getString();
        String detail = failed ? "" : passes + "/" + target + "  " + (passes * 100 / target) + "%";
        String local = localOnly && !failed ? SettingsScreen.text("offline.local").getString() : "";
        int width = Math.max(178, font.width(label) + font.width(detail) + 18);
        int height = failed ? 17 : local.isEmpty() ? 22 : 34;
        int color = fade(failed ? 0xFFFFBA76 : phase.equals("done") ? 0xFF82EBAC : 0xFF74DBFA, alpha);
        g.nextStratum();
        g.pose().pushMatrix();
        try {
            g.pose().translate(5, 5);
            float scale = Math.min(1f, (g.guiWidth() - 10f) / width);
            g.pose().scale(scale);
            g.fill(0, 0, width, height, fade(0xCF101418, alpha));
            g.text(font, label, 5, 4, failed ? color : fade(0xFFFFFFFF, alpha), false);
            if (failed) return;
            g.text(font, detail, width - 5 - font.width(detail), 4, color, false);
            g.fill(5, 15, width - 5, 18, fade(0xFF48535C, alpha));
            int length = (width - 10) * passes / target;
            if (length > 0) g.fill(5, 15, 5 + length, 18, color);
            if (!local.isEmpty()) g.text(font, local, 5, 22, fade(0xFFE3C99A, alpha), false);
        } finally {
            g.pose().popMatrix();
        }
    }
}
