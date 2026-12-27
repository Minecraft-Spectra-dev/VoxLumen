package dev.voxlumen;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * Optional bridge to the host's own canvas, text renderer and appearance preferences.
 * All symbols are resolved together, once. Do not load or bundle any Hyperion assets here.
 */
final class HyperionSkin {
    static final int TEXT = 0xFAFAF9, SUB = 0xBEBEBE;
    private static final String PREFIX = "dev.hyperion.client.";
    private static boolean unavailable;
    private static final class Holder {
        static final Api API = lookup();
        private static Api lookup() {
            try {
                return new Api();
            } catch (ClassNotFoundException absent) {
                return null;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError incompatible) {
                disable(incompatible);
                return null;
            }
        }
    }

    static boolean available() { return !unavailable && Holder.API != null; }

    static void disable(Throwable error) {
        if (!unavailable) Config.LOG.warn("Using the vanilla runtime dialog, Hyperion canvas unavailable", error);
        unavailable = true;
    }

    private static <T extends AccessibleObject> T access(T member) throws IllegalAccessException {
        if (!member.trySetAccessible()) throw new IllegalAccessException(member.toString());
        return member;
    }

    private static final class Api {
        final Constructor<?> create;
        final Field preferences, rgb, fill;
        final Method hue, percent, enabled, slice, icon, text, center, right, line, rail, width, wrap, flush;

        Api() throws ReflectiveOperationException {
            var loader = HyperionSkin.class.getClassLoader();
            var canvas = Class.forName(PREFIX + "Canvas", false, loader);
            var client = Class.forName(PREFIX + "HyperionClient", false, loader);
            preferences = access(client.getDeclaredField("preferences"));
            var theme = preferences.getType();
            hue = access(theme.getDeclaredMethod("hue"));
            percent = access(theme.getDeclaredMethod("percent", String.class));
            enabled = access(theme.getDeclaredMethod("enabled", String.class));
            rgb = access(hue.getReturnType().getDeclaredField("rgb"));
            fill = access(hue.getReturnType().getDeclaredField("fill"));
            create = access(canvas.getDeclaredConstructor(GuiGraphicsExtractor.class, Font.class));
            Class<?> f = float.class, i = int.class, s = String.class;
            slice = access(canvas.getDeclaredMethod("sliced", s, f, f, f, f, i, i, f));
            icon = access(canvas.getDeclaredMethod("icon", s, f, f, f, i));
            text = access(canvas.getDeclaredMethod("bounded", s, f, f, f, boolean.class, i, f));
            center = access(canvas.getDeclaredMethod("centered", s, f, f, f, boolean.class, i, f));
            right = access(canvas.getDeclaredMethod("right", s, f, f, f, boolean.class, i));
            line = access(canvas.getDeclaredMethod("line", f, f, f, f, i, f));
            rail = access(canvas.getDeclaredMethod("rail", f, f, f, f, i, f));
            width = access(canvas.getDeclaredMethod("width", s, f, boolean.class));
            wrap = access(canvas.getDeclaredMethod("wrap", s, i, i, i));
            flush = access(Class.forName(PREFIX + "ModernText", false, loader).getDeclaredMethod("flush"));
        }
    }

    private final Api api;
    private final Object canvas;
    final int accent, fill, light;
    final float opacity;
    final boolean motion;

    static HyperionSkin start(Object graphics, Object font) {
        if (!available()) return null;
        try {
            return new HyperionSkin(Holder.API, Holder.API.create.newInstance(graphics, font));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            disable(failure);
            return null;
        }
    }

    static HyperionSkin wrap(Object canvas) throws ReflectiveOperationException {
        return new HyperionSkin(Holder.API, canvas);
    }

    private HyperionSkin(Api api, Object canvas) throws ReflectiveOperationException {
        this.api = api;
        this.canvas = canvas;
        Object prefs = api.preferences.get(null);
        Object hue = api.hue.invoke(prefs);
        accent = api.rgb.getInt(hue);
        fill = api.fill.getInt(hue);
        light = lighten(accent, .53f);
        motion = (boolean) api.enabled.invoke(prefs, "motion");
        opacity = .978f - (int) api.percent.invoke(prefs, "transparency") * .0016f;
    }

    private static int lighten(int color, float amount) {
        int out = 0;
        for (int i = 0; i < 24; i += 8) {
            int v = (color >> i) & 255;
            out |= Math.round(v + (255 - v) * amount) << i;
        }
        return out;
    }

    private Object draw(Method method, Object... args) {
        try {
            return method.invoke(canvas, args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Hyperion canvas call failed", e);
        }
    }

    void shell(float x, float y, float w, float h) {
        for (int i = 5; i > 0; i--) slice("hudBg", x - i, y + 2 - i, w + i * 2, h + i * 2, 0, .018f * (6 - i));
        slice("hudBg", x, y, w, h, 0x181819, opacity);
        slice("hudRim", x, y, w, h, 0xFFFFFF, .19f);
    }

    void slice(String name, float x, float y, float w, float h, int color, float alpha) {
        draw(api.slice, name, x, y, w, h, 8, color, alpha);
    }

    void icon(String name, float x, float y, float size, int color) {
        draw(api.icon, name, x, y, size, color);
    }

    void text(String label, float x, float y, float size, boolean bold, int color, float maxWidth) {
        draw(api.text, label, x, y, size, bold, color, maxWidth);
    }

    void centered(String label, float x, float y, float size, boolean bold, int color, float maxWidth) {
        draw(api.center, label, x, y, size, bold, color, maxWidth);
    }

    void right(String label, float x, float y, float size, boolean bold, int color) {
        draw(api.right, label, x, y, size, bold, color);
    }

    void line(float x, float y, float w) {
        draw(api.line, x, y, w, .65f, 0xFFFFFF, .12f);
    }

    void rail(float x, float y, float w, float h, int color, float alpha) {
        draw(api.rail, x, y, w, h, color, alpha);
    }

    void button(float x, float y, float w, float h, String label, boolean primary, boolean active, float hot, boolean focused) {
        slice("dockButton", x, y, w, h, primary ? lighten(fill, .12f * hot) : 0xFFFFFF,
                !active ? .035f : primary ? 1f : .075f + .1f * hot);
        if (focused) slice("hudRim", x - 1, y - 1, w + 2, h + 2, light, 1f);
        centered(label, x + w * .5f, y + h * .5f, h * .45f, true, active ? TEXT : 0x9A9A9E, w - 8);
    }

    record Help(List<String> lines, float width) {}

    /** Use the host's line breaking and glyph metrics, including its fallback font. */
    @SuppressWarnings("unchecked")
    Help measure(String value) {
        var lines = (List<String>)draw(api.wrap, value, 210, 6, 9);
        float widest = 40;
        for (String line : lines) widest = Math.max(widest, (float)draw(api.width, line, 9f, false));
        return new Help(lines, Math.min(210, widest) + 16);
    }

    void tooltip(Help tip, float center, float top, float bottom, float screenWidth, float screenHeight) {
        float w = tip.width(), h = 10 + tip.lines().size() * 12;
        float x = Math.clamp(center - w / 2, 4f, Math.max(4f, screenWidth - w - 4));
        float y = bottom + h + 10 <= screenHeight ? bottom + 5 : Math.max(4, top - h - 5);
        slice("hudBg", x, y, w, h, 0x373738, 1);
        slice("hudRim", x, y, w, h, 0xFFFFFF, .25f);
        for (int i = 0; i < tip.lines().size(); i++) {
            centered(tip.lines().get(i), x + w / 2, y + 11 + i * 12, 9, false, TEXT, w - 12);
        }
    }

    void finish() { draw(api.flush); }
}
