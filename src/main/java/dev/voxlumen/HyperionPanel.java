package dev.voxlumen;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

/**
 * Keeps the optional side panel's draft, library shortcut and pre-save prompt in sync.
 * No Hyperion classes are linked at compile time. Resolve the supported panel shape before
 * intervening, so other releases can still use their normal schema and post-save prompt.
 */
public final class HyperionPanel {
    public interface Host {
        boolean vl$managesLibraries();
        HyperionPanel vl$qualityPanel();
    }

    private final Screen owner;
    private final Map<String, Object> draft;
    private final Map<?, ?> initial;
    private final Field rowField, part, x, y, w, h, ox, oy, scale, scroll, peek, tab;
    private final Object algorithmField, presetField, generatorField, multiplierField;
    private final Method preview, apply;
    private final Object aaChoice;
    private QualityDraft selection;
    private Values previous;
    private boolean broken, committing, restorePreview, previewing;
    private boolean utilityVisible, hovered;
    private float minX, minY, maxX, maxY;
    private int mouseX, mouseY;
    private long nextCheck, generation = -1;
    private List<RuntimeLibraries.Pack> missing = List.of();
    private String caption;

    private record Values(Upscaler.Backend algorithm, Reconstruction preset, FrameGen.Backend generator, int multiplier) {
        static Values read(Map<?, ?> values) {
            return new Values((Upscaler.Backend)values.get("upscaler"), (Reconstruction)values.get("reconstruction"),
                    (FrameGen.Backend)values.get("frameGen"), (int)values.get("frameGenMultiplier"));
        }

        QualityDraft selection() { return new QualityDraft(algorithm, preset, generator, multiplier); }
    }

    public static HyperionPanel connect(Screen screen) {
        if (!HyperionSkin.available()) return null;
        try {
            return new HyperionPanel(screen);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            Config.LOG.warn("Using standard Hyperion settings without inline library controls", e);
            return null;
        }
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        if (!field.trySetAccessible()) throw new IllegalAccessException(name);
        return field;
    }

    private static Method method(Class<?> type, String name) throws ReflectiveOperationException {
        Method method = type.getDeclaredMethod(name);
        if (!method.trySetAccessible()) throw new IllegalAccessException(name);
        return method;
    }

    @SuppressWarnings("unchecked")
    private HyperionPanel(Screen screen) throws ReflectiveOperationException {
        owner = screen;
        Class<?> type = screen.getClass();
        draft = (Map<String, Object>)field(type, "draft").get(screen);
        initial = (Map<?, ?>)field(type, "initial").get(screen);
        previous = Values.read(draft);
        selection = previous.selection();
        preview = method(type, "preview");
        apply = method(type, "apply");
        ox = field(type, "ox");
        oy = field(type, "oy");
        scale = field(type, "k");
        scroll = field(type, "scroll");
        peek = field(type, "peek");
        tab = field(type, "tab");

        // Match the fields by their bound Config keys, never by order or translated text.
        Class<?> control = Class.forName(type.getName() + "$Control", false, type.getClassLoader());
        part = field(control, "part");
        rowField = field(control, "field");
        x = field(control, "x");
        y = field(control, "y");
        w = field(control, "w");
        h = field(control, "h");
        Object schema = field(type, "api").get(screen);
        var fields = (List<?>)field(schema.getClass(), "fields").get(schema);
        Method key = method(rowField.getType(), "key");
        Object up = null, preset = null, gen = null, mult = null;
        for (var entry : fields) {
            switch ((String)key.invoke(entry)) {
                case "upscaler" -> up = entry;
                case "reconstruction" -> preset = entry;
                case "frameGen" -> gen = entry;
                case "frameGenMultiplier" -> mult = entry;
            }
        }
        if (up == null || preset == null || gen == null || mult == null) throw new NoSuchFieldException("Quality settings");
        algorithmField = up;
        presetField = preset;
        generatorField = gen;
        multiplierField = mult;
        Object aa = null;
        for (var choice : (List<?>)method(preset.getClass(), "choices").invoke(preset)) {
            if (method(choice.getClass(), "value").invoke(choice) == Reconstruction.DLAA) aa = choice;
        }
        aaChoice = aa;
        refresh();
    }

    /** The schema supplies a neutral fallback. Use the active method's name inside a live panel. */
    public static String antialiasLabel(Object field, Object choice) {
        var screen = Minecraft.getInstance().gui.screen();
        if (screen instanceof LibraryDownloadScreen dialog) screen = dialog.opener();
        if (screen instanceof Host host && host.vl$managesLibraries()) {
            var panel = host.vl$qualityPanel();
            if (field == panel.presetField && choice != null && choice == panel.aaChoice) {
                return SettingsScreen.text(panel.selection.algorithm() == Upscaler.Backend.FSR
                        ? "mode.native_aa" : "mode.dlaa").getString();
            }
        }
        return null;
    }

    public boolean active() { return !broken && HyperionSkin.available(); }

    private void disable(Throwable error) {
        broken = true;
        Config.LOG.warn("Hyperion library integration unavailable, keeping the standard panel", error);
    }

    public void shown() {
        nextCheck = 0;
        refresh();
        if (restorePreview && active() && Minecraft.getInstance().gui.screen() == owner) {
            restorePreview = false;
            invoke(preview);
        }
    }

    private void invoke(Method action) {
        try { action.invoke(owner); }
        catch (ReflectiveOperationException | LinkageError | RuntimeException e) { disable(e); }
    }

    public void activating(Object control) {
        try {
            if (tab.getInt(owner) == 0 && ((Enum<?>)part.get(control)).name().equals("RESET")) {
                // The host skips locked controls when resetting a tab. Clear the remembered
                // multiplier too, so selecting DLSS again starts at the actual default.
                selection = new QualityDraft(Config.defaults());
                draft.put("frameGenMultiplier", selection.multiplier());
            }
        } catch (IllegalAccessException failure) {
            disable(failure);
        }
    }

    public void startPreview() {
        changed();
        refresh();
        previewing = true;
    }

    public void finishPreview() { previewing = false; }

    public void tick() {
        if (Minecraft.getInstance().gui.screen() != owner) return;
        var before = missing;
        refresh();
        if (!before.equals(missing)) invoke(preview);
    }

    private void changed() {
        Values next = Values.read(draft);
        if (previous.equals(next)) return;
        if (next.algorithm != previous.algorithm) selection.algorithm(next.algorithm);
        if (next.preset != previous.preset) selection.preset(next.preset);
        if (next.generator != previous.generator) selection.generator(next.generator);
        if (next.multiplier != previous.multiplier) selection.multiplier(next.multiplier);
        draft.put("upscaler", selection.algorithm());
        draft.put("reconstruction", selection.preset());
        draft.put("frameGen", selection.generator());
        draft.put("frameGenMultiplier", selection.multiplier());
        previous = Values.read(draft);
        nextCheck = 0;
    }

    public boolean locked(Object field) {
        // While the host composes its preview, keep the applied settings for incomplete
        // feature pairs. The draft remains editable and is still used by Apply.
        if (previewing && !missing.isEmpty()) {
            if (field == algorithmField || field == presetField) {
                var pack = selection.algorithm().library;
                return pack != null && missing.contains(pack);
            }
            if (field == generatorField || field == multiplierField) {
                var pack = selection.generator().library;
                if (pack != null && missing.contains(pack)) return true;
            }
        }
        return field == multiplierField && !selection.variableMultiplier();
    }

    /** Open one confirmation for the entire draft before Hyperion saves and closes its panel. */
    public boolean confirm() {
        if (committing || initial.equals(draft)) return false;
        var needs = selection.missing();
        Values base = Values.read(initial);
        boolean modeChanged = base.algorithm != previous.algorithm || base.preset != previous.preset ||
                base.generator != previous.generator;
        if (!LibraryPrompts.shouldPromptOnCommit(modeChanged, needs)) return false;
        restorePreview = true;
        Minecraft.getInstance().gui.setScreen(LibraryDownloadScreen.forApply(owner, needs, () -> {
            committing = true;
            try {
                Minecraft.getInstance().gui.setScreen(owner);
                LibraryPrompts.markSkipped(selection.missing());
                LibraryPrompts.applyWithoutPostHook(() -> invoke(apply));
            } catch (IOException failure) {
                disable(failure);
            } finally {
                committing = false;
            }
        }));
        return true;
    }

    public void begin(GuiGraphicsExtractor g, int pointerX, int pointerY) {
        if (inside(pointerX, pointerY)) {
            g.requestCursor(com.mojang.blaze3d.platform.cursor.CursorTypes.POINTING_HAND);
        }
        utilityVisible = hovered = false;
        mouseX = pointerX;
        mouseY = pointerY;
    }

    private void refresh() {
        long now = System.nanoTime();
        if (now < nextCheck && generation == RuntimeLibraries.generation()) return;
        nextCheck = now + 1_000_000_000L;
        generation = RuntimeLibraries.generation();
        missing = selection.missing();
        caption = SettingsScreen.libraryLabel(missing).getString();
    }

    /** Called inside the host's scissor and panel transform. Keep its normal paint for every other row. */
    public boolean paint(Object canvas, Object control) {
        try {
            Object field = rowField.get(control);
            if (field != algorithmField && field != multiplierField && field != presetField) return false;
            String role = ((Enum<?>)part.get(control)).name();
            if (locked(field)) {
                if (role.equals("LABEL")) {
                    var skin = HyperionSkin.wrap(canvas);
                    float middle = y.getInt(control) + h.getInt(control) * .5f;
                    skin.text(SettingsScreen.text("frameGenMultiplier").getString(), x.getInt(control), middle, 15, false, HyperionSkin.SUB, 120);
                    String value = selection.generator() == FrameGen.Backend.OFF ? "—" : SettingsScreen.text("multiplier.fixedValue").getString();
                    skin.centered(value, 260, middle, 14, true, HyperionSkin.SUB, 104);
                }
                return true;
            }
            if (field == presetField && role.equals("ESTIMATE")) {
                var window = Minecraft.getInstance().getWindow();
                int width = Math.max(1, window.getWidth()), height = Math.max(1, window.getHeight());
                var size = selection.estimate(width, height);
                var skin = HyperionSkin.wrap(canvas);
                float middle = y.getInt(control) + h.getInt(control) * .5f;
                skin.text(SettingsScreen.text("estimate.label").getString(), x.getInt(control), middle, 13, false, HyperionSkin.SUB, 90);
                String value = size.width() + "×" + size.height() + " → " + width + "×" + height;
                skin.right(value, x.getInt(control) + w.getInt(control), middle, 13, true, HyperionSkin.TEXT);
                return true;
            }
            if (field == algorithmField && role.equals("LABEL")) {
                float k = scale.getFloat(owner);
                float left = x.getInt(control) + w.getInt(control) - 124, top = y.getInt(control) + 2;
                float offset = oy.getFloat(owner), body = top - scroll.getFloat(owner);
                minX = ox.getFloat(owner) + k * left;
                minY = offset + k * Math.max(60, body);
                maxX = minX + k * 124;
                maxY = offset + k * (body + 28);
                utilityVisible = !peek.getBoolean(owner) && maxY > minY;
                hovered = inside(mouseX, mouseY);
                var skin = HyperionSkin.wrap(canvas);
                int tint = missing.isEmpty() ? skin.light : 0xFFCD80;
                skin.slice("smallTab", left, top, 124, 28, tint, hovered ? .24f : .10f);
                skin.centered(caption, left + 62, top + 14, 13, true, tint, 115);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            disable(failure);
        }
        return false;
    }

    private boolean inside(double x, double y) {
        return utilityVisible && x >= minX && x < maxX && y >= minY && y < maxY;
    }

    public boolean click(MouseButtonEvent event) {
        if (event.button() != 1 || !inside(event.x(), event.y())) return false;
        var mc = Minecraft.getInstance();
        AbstractWidget.playButtonClickSound(mc.getSoundManager());
        restorePreview = true;
        mc.gui.setScreen(LibraryDownloadScreen.forSelection(owner, selection.missing()));
        return true;
    }

    public String hint(Object control) {
        try {
            Object field = rowField.get(control);
            if (locked(field)) return SettingsScreen.hint(selection.generator() == FrameGen.Backend.FSR_FG
                    ? "multiplier.fixed" : "multiplier.off").getString();
            if (field == algorithmField && hovered) return SettingsScreen.hint("lib.manage").getString();
        } catch (IllegalAccessException failure) {
            disable(failure);
        }
        return null;
    }
}
