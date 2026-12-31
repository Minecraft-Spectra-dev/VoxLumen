package dev.voxlumen;

import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.AbstractCycleButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

/**
 * Strictly two-level settings menu using only standard toggles, sliders and cycle buttons
 * (matching AGENTS.md and Hyperion's VoxMenus reflection contract).
 * Only Apply changes the renderer; missing vendor libraries open LibraryDownloadScreen.
 */
public final class SettingsScreen extends OptionsSubScreen {
    private final String page;
    private final Properties draft;
    private final SettingsScreen root;
    private final PresetTransfer files = new PresetTransfer();
    private final List<Button> categories = new ArrayList<>();
    private final List<Button> builtins = new ArrayList<>();
    private StringWidget fileStatus;
    private Button loadPreset, savePreset, reset, save;
    private final QualityDraft quality;
    // A page can be recreated while its shared draft is still open. Native and fixed
    // modes hide previous choices that are not represented in the saved properties.
    private QualityDraft rememberedQuality;
    private CycleButton<Upscaler.Backend> algorithm;
    private CycleButton<Reconstruction> preset;
    private ModelChoices models;
    private CycleButton<Enum<?>> model;
    private CycleButton<FrameGen.Backend> generation;
    private CycleButton<Integer> multiplier;
    private CycleButton<Reflex.Mode> reflex;
    private StringWidget estimate;
    private Button libraries;
    private List<RuntimeLibraries.Pack> missing;
    private long generationSeen;
    private boolean libraryBusy;
    private int ticks;

    // Loader-only installations can have just the vanilla resource pack.
    private static final Map<String, String> ZH = language("zh_cn"), EN = language("en_us");
    private static Map<String, String> language(String id) {
        var result = new HashMap<String, String>();
        try (var input = SettingsScreen.class.getResourceAsStream("/assets/voxlumen/lang/" + id + ".json")) {
            if (input != null) JsonParser.parseReader(new InputStreamReader(input, StandardCharsets.UTF_8))
                    .getAsJsonObject().entrySet().forEach(e -> result.put(e.getKey(), e.getValue().getAsString()));
        } catch (IOException | com.google.gson.JsonParseException ex) {
            Config.LOG.warn("Cannot load VoxLumen language {}", id, ex);
        }
        return result;
    }

    private static String translationKey(String key) {
        return key.startsWith("voxlumen.") ? key : "voxlumen." + key;
    }

    static String fallback(String key, boolean chinese) {
        String full = translationKey(key);
        return (chinese ? ZH : EN).getOrDefault(full, EN.getOrDefault(full, key));
    }

    static Component text(String key, Object... args) {
        var lang = Minecraft.getInstance().getLanguageManager().getSelected();
        return Component.translatableWithFallback(translationKey(key), fallback(key, lang.startsWith("zh_")), args);
    }
    public static Component titleText() { return text("title"); }

    public SettingsScreen(Screen parent, Options options) {
        this(parent, options, "", Config.current().properties());
    }
    private SettingsScreen(Screen parent, Options options, String page, Properties draft) {
        super(parent, options, page.isEmpty() ? titleText() : text("page." + page));
        this.page = page;
        this.draft = draft;
        root = parent instanceof SettingsScreen screen && screen.draft == draft ? screen : this;
        if (page.equals("upscaling")) {
            if (root != this) {
                if (root.rememberedQuality == null) root.rememberedQuality = new QualityDraft(Config.parse(draft));
                quality = root.rememberedQuality;
            } else {
                quality = new QualityDraft(Config.parse(draft));
            }
        } else {
            quality = null;
        }
    }

    @Override protected void addTitle() {
        if (page.isEmpty()) {
            // File operations stay outside the list of categories discovered by Hyperion.
            layout.setHeaderHeight(56);
            var header = layout.addToHeader(LinearLayout.vertical().spacing(4));
            header.addChild(new StringWidget(310, 10, title, font));
            var row = header.addChild(LinearLayout.horizontal().spacing(4));
            builtins.clear();
            for (var builtin : BuiltinPreset.values()) {
                builtins.add(row.addChild(Button.builder(text(builtin.key), b -> {
                    files.drop(List.of(builtin.entry), Config.parse(draft));
                    refreshFiles();
                }).width(builtin == BuiltinPreset.LOW ? 122 : 46).build()));
            }
            loadPreset = row.addChild(Button.builder(text("preset.import"), b -> fileAction(false)).width(65).build());
            savePreset = row.addChild(Button.builder(text("preset.export"), b -> fileAction(true)).width(65).build());
            fileStatus = header.addChild(new StringWidget(310, 10, Component.empty(), font));
            refreshFiles();
            return;
        }
        if (quality == null) {
            super.addTitle();
            return;
        }
        layout.setHeaderHeight(42);
        var row = layout.addToHeader(LinearLayout.horizontal().spacing(10));
        var details = row.addChild(LinearLayout.vertical().spacing(1));
        details.addChild(new StringWidget(182, 10, title, font));
        estimate = details.addChild(new StringWidget(182, 10, Component.empty(), font));
        libraries = row.addChild(Button.builder(text("lib.manage"), b ->
                minecraft.gui.setScreen(LibraryDownloadScreen.forSelection(this, quality.missing())))
                .width(118).build());
    }

    @Override protected void repositionElements() {
        super.repositionElements();
        if (quality != null && preset != null) syncQuality();
    }

    @Override public void tick() {
        super.tick();
        if (page.isEmpty() && files.tick(() -> Config.parse(draft), this::imported)) refreshFiles();
        if (quality != null && (generationSeen != RuntimeLibraries.generation() || ++ticks % 20 == 0)) {
            updateLibraries();
        }
    }

    private void fileAction(boolean export) {
        if (files.busy()) return;
        if (files.confirming()) files.confirm(export);
        else files.choose(PresetPicker.choose(minecraft.getWindow().handle(), export), Config.parse(draft),
                export ? Config.path() : null);
        refreshFiles();
    }

    @Override public void onFilesDrop(List<Path> paths) {
        if (root != this) {
            onClose();
            root.onFilesDrop(paths);
        } else if (page.isEmpty()) {
            files.drop(paths, Config.parse(draft));
            refreshFiles();
        }
    }

    private void imported(Config config) {
        draft.putAll(config.properties());
        rememberedQuality = null;
        reset.setMessage(text("reset"));
        save.setMessage(text("apply"));
        save.setTooltip(null);
    }

    static Component fileMessage(PresetTransfer files) {
        if (files.message().equals("drop")) return Component.empty();
        var color = switch (files.message()) {
            case "choosing", "reading", "writing" -> 0xFFCCCCCC;
            case "imported", "exported" -> 0xFF80E49A;
            case "confirm" -> 0xFFFFDD77;
            default -> 0xFFFF8888;
        };
        return text("preset." + files.message(), files.file() == null ? "" : String.valueOf(files.file().getFileName()))
                .copy().withColor(color);
    }

    private void refreshFiles() {
        if (fileStatus == null) return;
        fileStatus.setMessage(fileMessage(files));
        loadPreset.setMessage(text("preset." + files.action(false)));
        savePreset.setMessage(text("preset." + files.action(true)));
        savePreset.setTooltip(files.confirming() ? Tooltip.create(Component.literal(files.file().toString())) : null);
        loadPreset.active = savePreset.active = !files.busy();
        boolean editable = !files.busy() && !files.confirming();
        for (var button : builtins) button.active = editable;
        for (var button : categories) button.active = editable;
        if (save != null) save.active = reset.active = editable;
    }

    private void updateLibraries() {
        long currentGeneration = RuntimeLibraries.generation();
        if (models.backend != quality.algorithm() || generationSeen != currentGeneration) {
            models.select(quality.algorithm());
            model.setValue(models.selected(draft));
            model.active = models.values.size() > 1;
        }
        generationSeen = currentGeneration;
        var needed = quality.missing();
        boolean busy = needed.stream().anyMatch(RuntimeLibraries::downloading);
        if (needed.equals(missing) && busy == libraryBusy) return;
        missing = needed;
        libraryBusy = busy;
        if (libraries != null) libraries.setMessage(libraryLabel(needed));
    }

    static Component libraryLabel(List<RuntimeLibraries.Pack> needed) {
        if (needed.isEmpty()) return text("lib.manage");
        boolean running = needed.stream().anyMatch(RuntimeLibraries::downloading);
        return text(running ? "lib.selection.busy" : "lib.selection.missing", needed.size()).copy()
                .withColor(running ? 0xFF99DDFF : 0xFFFFDD77);
    }

    private void changed() {
        quality.write(draft);
        syncQuality();
    }

    private void syncQuality() {
        algorithm.setValue(quality.algorithm());
        preset.setValue(quality.preset());
        generation.setValue(quality.generator());
        multiplier.setValue(quality.multiplier());
        multiplier.active = quality.variableMultiplier();
        if (!multiplier.active) {
            boolean fsr = quality.generator() == FrameGen.Backend.FSR_FG;
            multiplier.setMessage(text(fsr ? "multiplier.fixed" : "multiplier.off"));
        }
        reflex.setValue(reflexMode());
        reflex.active = Reflex.Mode.choices(quality.generator()).size() > 1;
        if (estimate != null) estimate.setMessage(estimate().copy().withColor(0xFFCCCCCC));
        missing = null;
        updateLibraries();
    }

    private void pair(AbstractWidget left, AbstractWidget right) {
        left.setWidth(150);
        right.setWidth(150);
        list.addSmall(left, right);
    }

    private Button category(String key) {
        var button = Button.builder(text("page." + key), b -> minecraft.gui.setScreen(
                new SettingsScreen(this, options, key, draft))).width(150).build();
        categories.add(button);
        return button;
    }
    private int value(String key) { return Integer.parseInt(draft.getProperty(key)); }
    private CycleButton<Boolean> toggleButton(String key) {
        return CycleButton.onOffBuilder(Boolean.parseBoolean(draft.getProperty(key)))
                .create(0, 0, 310, 20, text(key), (button, v) -> draft.setProperty(key, v.toString()));
    }
    private void toggle(String key) { list.addBig(toggleButton(key)); }
    private CycleButton<Integer> choiceButton(String key, String prefix, Integer... values) {
        return CycleButton.<Integer>builder(v -> prefix.isEmpty() ? Component.literal(v.toString()) : text(prefix + "." + v),
                    value(key)).withValues(values)
                .create(0, 0, 310, 20, text(key), (button, v) -> draft.setProperty(key, v.toString()));
    }
    private void choice(String key, String prefix, Integer... values) {
        list.addBig(choiceButton(key, prefix, values));
    }
    private SettingSlider sliderButton(String key, int min, int max, int step, String unit) {
        return new SettingSlider(key, unit, min, max, step, value(key), v -> draft.setProperty(key, Integer.toString(v)));
    }
    private void slider(String key, int min, int max, int step, String unit) {
        list.addBig(sliderButton(key, min, max, step, unit));
    }
    private Component estimate() {
        int w = Math.max(1, minecraft.getWindow().getWidth()), h = Math.max(1, minecraft.getWindow().getHeight());
        var size = quality.estimate(w, h);
        return text("estimate", size.width(), size.height(), w, h);
    }
    private Component modeName(Reconstruction mode) {
        if (mode == Reconstruction.DLAA && quality.algorithm() == Upscaler.Backend.FSR) return text("mode.native_aa");
        return text("mode." + mode.name().toLowerCase(Locale.ROOT));
    }

    // One native cycle button follows the active backend. Keep the other choices in the
    // shared draft, including a saved FSR version while its provider is unavailable.
    private Reflex.Mode reflexMode() {
        return Reflex.Mode.parse(draft.getProperty("reflex")).forGenerator(quality.generator());
    }

    private record ReflexChoices(QualityDraft quality) implements AbstractCycleButton.ValueListSupplier<Reflex.Mode> {
        @Override public List<Reflex.Mode> getDefaultList() { return Reflex.Mode.choices(quality.generator()); }
        @Override public List<Reflex.Mode> getSelectedList() { return getDefaultList(); }
    }

    private static final class ModelChoices implements AbstractCycleButton.ValueListSupplier<Enum<?>> {
        Upscaler.Backend backend;
        String property;
        List<Enum<?>> values = List.of(DlssPreset.AUTO);

        void select(Upscaler.Backend backend) {
            this.backend = backend;
            property = switch (backend) {
                case DLSS -> "dlssPreset";
                case DLSS_RR -> "rrPreset";
                case FSR -> "fsrVersion";
                case NATIVE -> null;
            };
            values = switch (backend) {
                case DLSS, DLSS_RR -> List.of(DlssPreset.choices(backend));
                case FSR -> List.of(FsrVersion.choices());
                case NATIVE -> List.of(DlssPreset.AUTO);
            };
        }

        Enum<?> selected(Properties draft) {
            if (property != null) {
                String saved = draft.getProperty(property);
                for (var option : values) if (option.name().equals(saved)) return option;
            }
            return values.getFirst();
        }

        @Override public List<Enum<?>> getDefaultList() { return values; }
        @Override public List<Enum<?>> getSelectedList() { return values; }
    }

    private Component modelName(Enum<?> option) {
        if (models.property == null) return CommonComponents.optionNameValue(text("model"), Component.literal("—"));
        Component name;
        if (option instanceof FsrVersion version) {
            String provider = version.providerName();
            name = provider == null ? text(version.key()) : Component.literal(provider);
        } else {
            name = text(((DlssPreset) option).key());
        }
        return CommonComponents.optionNameValue(text(models.property), name);
    }

    private <E extends Enum<E>> void gradingChoice(String key,E initial,E[] values) {
        list.addBig(CycleButton.<E>builder(mode->text(key+"."+mode.name().toLowerCase(Locale.ROOT)),initial)
                .withValues(values)
                .create(0,0,310,20,text(key),(button,v)->draft.setProperty(key,v.name())));
    }
    private void materialControls() {
        var mode = Config.MaterialMode.read(draft);
        var glow = sliderButton("oreGlow", 0, 300, 1, "%");
        var style = choiceButton("parallaxMode", "parallaxMode", 0, 1);
        var depth = sliderButton("parallaxDepth", 0, 50, 1, "%");
        Consumer<Config.MaterialMode> update = selected -> {
            glow.active = selected == Config.MaterialMode.INTEGRATED;
            style.active = depth.active = selected == Config.MaterialMode.LAB_PBR;
        };
        update.accept(mode);
        list.addBig(CycleButton.<Config.MaterialMode>builder(
                        m -> text("materialMode." + m.name().toLowerCase(Locale.ROOT)), mode)
                .withValues(Config.MaterialMode.values())
                .create(0, 0, 310, 20, text("materialMode"), (button, selected) -> {
                    draft.setProperty("materialMode", selected.name());
                    update.accept(selected);
                }));
        list.addBig(glow);
        list.addBig(style);
        list.addBig(depth);
    }

    @Override protected void addOptions() {
        switch (page) {
            case "" -> {
                categories.clear();
                pair(category("upscaling"), category("performance"));
                pair(category("shadows"), category("volumes"));
                pair(category("materials"), category("waves"));
                pair(category("sky"), category("fogBanks"));
                pair(category("cloudLayers"), category("upperClouds"));
                pair(category("exposure"), category("color"));
            }
            case "upscaling" -> {
                algorithm = CycleButton.<Upscaler.Backend>builder(b -> text("upscaler.short." +
                        b.name().toLowerCase(Locale.ROOT)), quality.algorithm())
                        .withValues(Upscaler.Backend.values())
                        .create(0, 0, 150, 20, text("upscaler"), (button, v) -> { quality.algorithm(v); changed(); });
                preset = CycleButton.<Reconstruction>builder(this::modeName, quality.preset())
                        .withValues(Reconstruction.values())
                        .create(0, 0, 150, 20, text("mode"), (button, v) -> { quality.preset(v); changed(); });
                pair(algorithm, preset);
                models = new ModelChoices();
                model = CycleButton.<Enum<?>>builder(this::modelName, DlssPreset.AUTO)
                        .withValues(models).displayOnlyValue()
                        .create(0, 0, 310, 20, text("model"), (button, selected) -> {
                            if (button.active) draft.setProperty(models.property, selected.name());
                        });
                list.addBig(model);
                generation = CycleButton.<FrameGen.Backend>builder(b -> text("frameGen.short." +
                        b.name().toLowerCase(Locale.ROOT)), quality.generator())
                        .withValues(FrameGen.Backend.values())
                        .create(0, 0, 150, 20, text("frameGen"), (button, v) -> { quality.generator(v); changed(); });
                multiplier = CycleButton.<Integer>builder(v -> text("multiplier." + v), quality.multiplier())
                        .withValues(2, 3, 4)
                        .create(0, 0, 150, 20, text("frameGenMultiplier"), (button, v) -> { quality.multiplier(v); changed(); });
                pair(generation, multiplier);
                reflex = CycleButton.<Reflex.Mode>builder(m -> quality.generator() == FrameGen.Backend.FSR_FG
                                ? text("reflex.fsr") : text("reflex." + m.name().toLowerCase(Locale.ROOT)), reflexMode())
                        .withValues(new ReflexChoices(quality))
                        .create(0, 0, 310, 20, text("reflex"), (button, v) -> draft.setProperty("reflex", v.name()));
                list.addBig(reflex);
                syncQuality();
            }
            case "performance" -> {
                pair(choiceButton("samples", "", 1, 2, 4), choiceButton("denoise", "strength", 0, 1, 2, 3, 4));
                slider("bounces", 1, 5, 1, "");
                slider("specularBounces", 1, 8, 1, "");
                toggle("restirGI");
                toggle("adaptiveRendering");
                toggle("progressive");
                slider("offlineSamples", 64, 4096, 64, "");
                slider("sectionsPerFrame", 1, 32, 1, "");
                slider("terrainMiB", 128, 4096, 128, " MiB");
                slider("dynamicQuads", 1024, 131072, 1024, "");
                toggle("leafCulling");
                toggle("diagnostics");
                toggle("stageDebug");
            }
            case "shadows" -> {
                slider("shadowWidth", 0, 100, 1, "%");
                slider("sunShadowSmoothing", 0, 100, 1, "%");
                slider("fillLightStrength", 0, 200, 1, "%");
                toggle("rtao");
                slider("aoStrength", 0, 100, 1, "%");
                slider("aoRadius", 25, 250, 1, " cm");
                slider("nightBrightness", 0, 200, 1, "%");
                toggle("handLighting");
                toggle("firstPersonPlayer");
                slider("particleGlow", 0, 300, 1, "%");
                slider("portalGlow", 0, 300, 1, "%");
            }
            case "volumes" -> {
                toggle("volumetricLighting");
                choice("volumeQuality", "quality", 0, 1, 2);
                slider("volumeDistance", 8, 192, 1, "");
                slider("volumeDensity", 0, 300, 1, "%");
                slider("volumeAnisotropy", 0, 90, 1, "%");
                slider("volumeSun", 0, 300, 1, "%");
                slider("volumeMoon", 0, 300, 1, "%");
                slider("volumeCloudShadows", 0, 100, 1, "%");
                slider("volumeLocal", 0, 300, 1, "%");
                slider("volumeLightning", 0, 300, 1, "%");
            }
            case "materials" -> {
                materialControls();
                toggle("stainedGlassTexture");
                slider("glassTintStrength", 0, 200, 1, "%");
                pair(toggleButton("volumetricFire"), toggleButton("enhancedLava"));
                slider("subsurfaceScattering", 0, 200, 1, "%");
            }
            case "waves" -> {
                pair(toggleButton("waterWaves"), choiceButton("waveDetail", "quality", 0, 1, 2));
                toggle("vanillaWater");
                slider("waveStrength", 0, 200, 1, "%");
                slider("waveScale", 25, 400, 1, "%");
                slider("waveSpeed", 0, 300, 1, "%");
                slider("interactionStrength", 0, 300, 1, "%");
                slider("causticStrength", 0, 100, 1, "%");
                slider("causticDispersion", 0, 200, 1, "%");
                slider("volumeWater", 0, 300, 1, "%");
            }
            case "sky" -> {
                toggle("atmosphere");
                slider("skySaturation", 0, 200, 1, "%");
                slider("celestialTilt", -80, 80, 1, "°");
                slider("sunHalo", 0, 200, 1, "%");
                pair(toggleButton("precipitation"), toggleButton("lightning"));
                toggle("rainPuddles");
                slider("puddleDistance", 1, 32, 1, "");
                slider("endSkyDetail", 0, 200, 1, "%");
                slider("endDragonDarkening", 0, 80, 1, "%");
            }
            case "fogBanks" -> {
                choice("fogMode", "fogMode", 0, 1, 2);
                slider("fogDensity", 0, 200, 1, "%");
                slider("fogCoverage", 0, 100, 1, "%");
                slider("fogHeight", -64, 320, 1, "");
                slider("fogThickness", 4, 160, 1, "");
                slider("fogSize", 16, 256, 1, "");
                slider("fogSpeed", 0, 400, 1, "%");
            }
            case "cloudLayers" -> {
                pair(toggleButton("volumetricClouds"), choiceButton("cloudQuality", "quality", 0, 1, 2));
                toggle("cartoonClouds");
                slider("cloudResolution", 50, 150, 5, "%");
                slider("cloudShadows", 0, 100, 1, "%");
                choice("cloudType", "cloudType", 0, 1, 2);
                slider("cloudCoverage", 0, 100, 1, "%");
                slider("cloudDensity", 0, 300, 1, "%");
                slider("cloudHeight", 96, 3000, 4, "");
                slider("cloudThickness", 40, 2000, 5, "");
                slider("cloudSpeed", 0, 400, 1, "%");
                slider("cloudNoiseDensity", 0, 100, 1, "%");
                slider("cloudDetail", 1, 6, 1, "");
            }
            case "upperClouds" -> {
                toggle("highClouds");
                choice("highCloudType", "highCloudType", 0, 1);
                slider("highCloudCoverage", 0, 100, 1, "%");
                slider("highCloudDensity", 0, 200, 1, "%");
                slider("highCloudGap", 240, 3600, 20, "");
                slider("highCloudSpeed", 0, 400, 1, "%");
            }
            case "exposure" -> {
                gradingChoice("toneMap", Config.ToneMap.parse(draft.getProperty("toneMap")), Config.ToneMap.values());
                gradingChoice("autoExposure", Config.AutoExposure.parse(draft.getProperty("autoExposure")), Config.AutoExposure.values());
                slider("exposureTenths", -40, 40, 1, " EV");
                slider("contrast", 50, 150, 1, "%");
                slider("shadows", -100, 100, 1, "%");
                slider("highlights", -100, 100, 1, "%");
                slider("bloomStrength", 0, 200, 1, "%");
                slider("lensFlare", 0, 200, 1, "%");
                toggle("depthOfField");
                slider("dofStrength", 0, 200, 1, "%");
                toggle("autoFocus");
                slider("focusDistance", 1, 128, 1, "");
                toggle("catEye");
                slider("catEyeStrength", 0, 100, 1, "%");
            }
            case "color" -> {
                slider("temperature", -100, 100, 1, "");
                slider("tint", -100, 100, 1, "");
                slider("hue", -180, 180, 1, "°");
                slider("saturation", 0, 200, 1, "%");
                slider("vibrance", -100, 100, 1, "%");
                slider("redGain", 0, 200, 1, "%");
                slider("greenGain", 0, 200, 1, "%");
                slider("blueGain", 0, 200, 1, "%");
            }
            default -> throw new IllegalStateException(page);
        }
    }

    @Override protected void addFooter() {
        var row = layout.addToFooter(LinearLayout.horizontal().spacing(5));
        if (!page.isEmpty()) {
            row.addChild(Button.builder(text("back"), b -> onClose()).width(200).build());
            return;
        }
        reset = row.addChild(Button.builder(text("reset"), b -> {
            var defaults = Config.defaults().properties();
            draft.putAll(defaults);
            rememberedQuality = null;
            files.clear();
            refreshFiles();
            b.setMessage(text("resetDone"));
        }).width(95).build());
        row.addChild(Button.builder(text("cancel"), b -> onClose()).width(85).build());
        save = row.addChild(Button.builder(text("apply"), b -> commit()).width(120).build());
        refreshFiles();
    }

    private void commit() {
        var cfg = Config.parse(draft);
        var missing = RuntimeLibraries.missingFor(cfg);
        if (LibraryPrompts.shouldPromptOnCommit(Config.current(), cfg, missing)) {
            minecraft.gui.setScreen(LibraryDownloadScreen.forApply(this, missing, () -> applyConfig(cfg, true)));
            return;
        }
        applyConfig(cfg, false);
    }

    private void applyConfig(Config cfg, boolean fromDialog) {
        try {
            if (fromDialog) {
                LibraryPrompts.markSkipped(RuntimeLibraries.missingFor(cfg));
            }
            LibraryPrompts.applyWithoutPostHook(() -> Config.apply(cfg));
            onClose();
        } catch (IOException | SecurityException error) {
            Config.LOG.error("Cannot save VoxLumen settings", error);
            if (fromDialog) minecraft.gui.setScreen(this);
            save.setMessage(text("error").copy().withColor(0xFF7777));
            save.setTooltip(Tooltip.create(Component.literal(String.valueOf(error.getMessage()))));
        }
    }

    @Override public void removed() {
        // Ignore late picker and import results, including when returning to a reused Screen.
        files.clear();
        refreshFiles();
    }
}
