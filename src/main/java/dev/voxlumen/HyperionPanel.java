package dev.voxlumen;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shares the draft, runtime status and pre-save prompt with Hyperion. The host owns its toolbar.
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
    private final Field rowField, part, tab;
    private final Object algorithmField, presetField, generatorField, multiplierField;
    private Object glowField, reliefStyleField, reliefDepthField;
    private Object dlssField, rrField, fsrField, reflexField;
    private final Map<Object, FsrVersion> versions = new IdentityHashMap<>();
    private final Map<Object, Reflex.Mode> reflexModes = new IdentityHashMap<>();
    private List<?> allVersions = List.of(), installedVersions = List.of();
    private List<?> allReflex = List.of(), availableReflex = List.of();
    private Upscaler.Backend modelBackend;
    private FrameGen.Backend displayedGenerator;
    private Method rebuild;
    private boolean resetting;
    private final Method preview, apply;
    private final Object aaChoice;
    private QualityDraft selection;
    private Values previous;
    private boolean broken, committing, restorePreview, previewing;
    private final Object schema;
    private Method compose, values;
    private final PresetTransfer files = new PresetTransfer();
    private final SystemToast.SystemToastId fileToast = new SystemToast.SystemToastId();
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
        try {
            return new HyperionPanel(screen);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            Config.LOG.warn("Using standard Hyperion settings without the draft integration", e);
            return null;
        }
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        if (!field.trySetAccessible()) throw new IllegalAccessException(name);
        return field;
    }

    private static Method method(Class<?> type, String name, Class<?>... params) throws ReflectiveOperationException {
        Method method = type.getDeclaredMethod(name, params);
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
        tab = field(type, "tab");

        // Match the fields by their bound Config keys, never by order or translated text.
        Class<?> control = Class.forName(type.getName() + "$Control", false, type.getClassLoader());
        part = field(control, "part");
        rowField = field(control, "field");
        schema = field(type, "api").get(screen);
        try {
            compose = method(schema.getClass(), "compose", Map.class);
            values = method(schema.getClass(), "values", Object.class);
        } catch (ReflectiveOperationException unsupported) {
            // Only the preset toolbar needs the host's typed draft conversion.
            Config.LOG.warn("Using Hyperion without preset transfers", unsupported);
        }
        var fields = (List<?>)field(schema.getClass(), "fields").get(schema);
        Method key = method(rowField.getType(), "key");
        Object up = null, preset = null, gen = null, mult = null;
        for (var entry : fields) {
            switch ((String)key.invoke(entry)) {
                case "upscaler" -> up = entry;
                case "reconstruction" -> preset = entry;
                case "dlssPreset" -> dlssField = entry;
                case "rrPreset" -> rrField = entry;
                case "fsrVersion" -> fsrField = entry;
                case "frameGen" -> gen = entry;
                case "frameGenMultiplier" -> mult = entry;
                case "reflex" -> reflexField = entry;
                case "effects.oreGlow" -> glowField = entry;
                case "parallaxMode" -> reliefStyleField = entry;
                case "parallaxDepth" -> reliefDepthField = entry;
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
        if (fsrField != null) {
            allVersions = (List<?>)method(fsrField.getClass(), "choices").invoke(fsrField);
            for (var choice : allVersions) {
                if (method(choice.getClass(), "value").invoke(choice) instanceof FsrVersion version)
                    versions.put(choice, version);
            }
        }
        if (reflexField != null) {
            allReflex = (List<?>)method(reflexField.getClass(), "choices").invoke(reflexField);
            for (var choice : allReflex) {
                if (method(choice.getClass(), "value").invoke(choice) instanceof Reflex.Mode mode)
                    reflexModes.put(choice, mode);
            }
        }
        if (fsrField != null || reflexField != null) rebuild = method(type, "rebuild");
    }

    /** The schema supplies a neutral fallback. Use the active method's name inside a live panel. */
    public static String choiceLabel(Object field, Object choice) {
        var screen = Minecraft.getInstance().gui.screen();
        if (screen instanceof LibraryDownloadScreen dialog) screen = dialog.opener();
        if (screen instanceof Host host && host.vl$managesLibraries()) {
            var panel = host.vl$qualityPanel();
            if (field == panel.fsrField) {
                var version = panel.versions.get(choice);
                if (version != null) return version.providerName();
            }
            if (field == panel.presetField && choice != null && choice == panel.aaChoice) {
                return SettingsScreen.text(panel.selection.algorithm() == Upscaler.Backend.FSR
                        ? "mode.native_aa" : "mode.dlaa").getString();
            }
        }
        return null;
    }

    public boolean active() { return !broken; }

    public static List<Path> presetList(List<Path> local, boolean export) {
        return BuiltinPreset.listing(local, export);
    }

    public static String presetLabel(Path path) {
        var builtin = BuiltinPreset.selected(path);
        return builtin == null ? null : SettingsScreen.text("preset.builtin", SettingsScreen.text(builtin.key)).getString();
    }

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
            resetting = ((Enum<?>)part.get(control)).name().equals("RESET");
            if (resetting && tab.getInt(owner) == 0) {
                // The host skips locked controls when resetting a tab. Clear the remembered
                // multiplier too, so selecting DLSS again starts at the actual default.
                selection = new QualityDraft(Config.defaults());
                draft.put("frameGenMultiplier", selection.multiplier());
            }
        } catch (IllegalAccessException failure) {
            disable(failure);
        }
    }

    public void activated() { resetting = false; }

    public void startPreview() {
        changed();
        refresh();
        previewing = true;
    }

    public void finishPreview() { previewing = false; }

    public void tick() {
        if (Minecraft.getInstance().gui.screen() != owner) return;
        if (files.busy() && files.tick(this::snapshot, this::imported)) notifyTransfer();
        var before = missing;
        refresh();
        if (!before.equals(missing)) invoke(preview);
    }

    private Config snapshot() {
        try {
            return (Config)compose.invoke(schema, draft);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            disable(failure);
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private void imported(Config config) {
        try {
            var loaded = (Map<String, Object>)values.invoke(schema, config);
            previous = Values.read(loaded);
            selection = previous.selection();
            draft.putAll(loaded);
            nextCheck = 0;
            invoke(preview);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            disable(failure);
        }
    }

    public void dropped(List<Path> paths) {
        if (values == null || files.busy() || files.confirming()) return;
        Config config = snapshot();
        if (config == null) return;
        files.drop(paths, config);
        notifyTransfer();
    }

    public void removed() { files.clear(); }

    private void notifyTransfer() {
        if (!active() || files.busy() || files.message().equals("drop")) return;
        SystemToast.addOrUpdate(Minecraft.getInstance().gui.toastManager(), fileToast, SettingsScreen.titleText(),
                SettingsScreen.fileMessage(files));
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

    public boolean hiddenModel(Object field) {
        if (field == null) return false;
        return field == dlssField && selection.algorithm() != Upscaler.Backend.DLSS
                || field == rrField && selection.algorithm() != Upscaler.Backend.DLSS_RR
                || field == fsrField && selection.algorithm() != Upscaler.Backend.FSR;
    }

    public List<?> choices(List<?> choices) {
        if (choices == allReflex && !availableReflex.isEmpty()) return availableReflex;
        return choices == allVersions && !installedVersions.isEmpty() ? installedVersions : choices;
    }

    // Highlight the effective mode without writing a forced value into the
    // host's draft, which is also used for preset export and dirty checks.
    public Object selectedValue(Object value) {
        return value instanceof Reflex.Mode mode ? mode.forGenerator(selection.generator()) : value;
    }

    public boolean locked(Object field) {
        if (!resetting && field != null && field == reflexField && selection.generator() == FrameGen.Backend.FSR_FG)
            return true;
        if (!resetting && field != null && (hiddenModel(field) || field == fsrField && installedVersions.size() < 2)) return true;
        // Keep inactive material values in the draft and let a full tab reset restore both modes.
        if (!resetting && field != null && draft.get("materialMode") instanceof Config.MaterialMode mode) {
            if (field == glowField) return mode != Config.MaterialMode.INTEGRATED;
            if (field == reliefStyleField || field == reliefDepthField) return mode != Config.MaterialMode.LAB_PBR;
        }
        // While the host composes its preview, keep the applied settings for incomplete
        // feature pairs. The draft remains editable and is still used by Apply.
        if (previewing && !missing.isEmpty()) {
            if (field == algorithmField || field == presetField || field == dlssField || field == rrField || field == fsrField) {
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

    private void refresh() {
        long now = System.nanoTime();
        long currentGeneration = RuntimeLibraries.generation();
        boolean librariesChanged = generation != currentGeneration;
        if (now < nextCheck && !librariesChanged) return;
        nextCheck = now + 1_000_000_000L;
        generation = currentGeneration;
        missing = selection.missing();
        caption = SettingsScreen.libraryLabel(missing).getString();
        // Hyperion materializes the controls once per tab. Keep keyboard
        // cycling on the same choices as the visible model and Reflex rows.
        if (rebuild != null && (modelBackend != selection.algorithm()
                || displayedGenerator != selection.generator()
                || librariesChanged && selection.algorithm() == Upscaler.Backend.FSR)) {
            modelBackend = selection.algorithm();
            displayedGenerator = selection.generator();
            var modes = Reflex.Mode.choices(displayedGenerator);
            availableReflex = allReflex.stream().filter(c -> reflexModes.containsKey(c) && modes.contains(reflexModes.get(c))).toList();
            if (modelBackend == Upscaler.Backend.FSR) {
                var available = List.of(FsrVersion.choices());
                installedVersions = allVersions.stream().filter(c -> available.contains(versions.get(c))).toList();
            }
            invoke(rebuild);
        }
    }

    /** Expose the same algorithm-specific render size used by the native settings screen. */
    public RenderSize estimate(int width, int height) {
        return selection.estimate(width, height);
    }

    // Hyperion supplies its own fallback descriptions, including a title-screen
    // warning for every locked control. Leave the host's toolbar untouched.
    public boolean isSetting(Object control) {
        try {
            return rowField.get(control) != null;
        } catch (IllegalAccessException failure) {
            disable(failure);
            return false;
        }
    }
}
