package dev.voxlumen;

import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Strictly two-level settings menu using only standard toggles, sliders and cycle buttons
 * (matching AGENTS.md and Hyperion's VoxMenus reflection contract).
 * Only Apply changes the renderer; missing vendor libraries open LibraryDownloadScreen.
 */
public final class SettingsScreen extends OptionsSubScreen {
    private final String page;
    private final Properties draft;
    private Button save;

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

    static Component text(String key, Object... args) {
        String full = "voxlumen." + key;
        var lang = Minecraft.getInstance().getLanguageManager().getSelected();
        String fallback = (lang.startsWith("zh_") ? ZH : EN).getOrDefault(full, EN.getOrDefault(full, key));
        return Component.translatableWithFallback(full, fallback, args);
    }
    static Component hint(String key) { return text("hint." + key); }
    public static Component titleText() { return text("title"); }

    public SettingsScreen(Screen parent, Options options) {
        this(parent, options, "", Config.current().properties());
    }
    private SettingsScreen(Screen parent, Options options, String page, Properties draft) {
        super(parent, options, page.isEmpty() ? titleText() : text("page." + page));
        this.page = page;
        this.draft = draft;
    }
    private void category(String key) {
        list.addBig(Button.builder(text("page." + key), b -> minecraft.gui.setScreen(
                new SettingsScreen(this, options, key, draft))).width(310).tooltip(hint("page." + key)).build());
    }
    private int value(String key) { return Integer.parseInt(draft.getProperty(key)); }
    private void toggle(String key) {
        list.addBig(CycleButton.onOffBuilder(Boolean.parseBoolean(draft.getProperty(key)))
                .withTooltip(v -> Tooltip.create(hint(key)))
                .create(0, 0, 310, 20, text(key), (button, v) -> draft.setProperty(key, v.toString())));
    }
    private void choice(String key, String prefix, Integer... values) {
        list.addBig(CycleButton.<Integer>builder(v -> prefix.isEmpty() ? Component.literal(v.toString()) : text(prefix + "." + v),
                    value(key)).withValues(values).withTooltip(v -> Tooltip.create(hint(key)))
                .create(0, 0, 310, 20, text(key), (button, v) -> draft.setProperty(key, v.toString())));
    }
    private void slider(String key, int min, int max, int step, String unit) {
        list.addBig(new SettingSlider(key, unit, min, max, step, value(key), v -> draft.setProperty(key, Integer.toString(v))));
    }
    private <E extends Enum<E>> void gradingChoice(String key,E initial,E[] values) {
        list.addBig(CycleButton.<E>builder(mode->text(key+"."+mode.name().toLowerCase(Locale.ROOT)),initial)
                .withValues(values)
                .withTooltip(mode->Tooltip.create(hint(key+"."+mode.name().toLowerCase(Locale.ROOT))))
                .create(0,0,310,20,text(key),(button,v)->draft.setProperty(key,v.name())));
    }
    private Tooltip resolutionHint(Reconstruction mode) {
        int w = Math.max(1, minecraft.getWindow().getWidth()), h = Math.max(1, minecraft.getWindow().getHeight());
        var size = mode.estimate(w, h);
        return Tooltip.create(hint(mode.name().toLowerCase(Locale.ROOT)).copy().append(Component.literal("\n"))
                .append(text("estimate", size.width(), size.height(), w, h)));
    }
    private Tooltip upscalerHint(Upscaler.Backend backend) {
        var base = hint("upscaler." + backend.name().toLowerCase(Locale.ROOT)).copy();
        if (backend.library != null) {
            boolean ready = RuntimeLibraries.isInstalled(backend.library);
            base.append(Component.literal("\n")).append(text(ready ? "lib.tip.ready" : "lib.tip.missing"));
        }
        return Tooltip.create(base);
    }
    private Tooltip frameGenHint(FrameGen.Backend backend) {
        var base = hint("frameGen." + backend.name().toLowerCase(Locale.ROOT)).copy();
        if (backend.library != null) {
            boolean ready = RuntimeLibraries.isInstalled(backend.library);
            base.append(Component.literal("\n")).append(text(ready ? "lib.tip.ready" : "lib.tip.missing"));
        }
        return Tooltip.create(base);
    }

    @Override protected void addOptions() {
        switch (page) {
            case "" -> {
                category("quality");
                category("lighting");
                category("water");
                category("clouds");
                category("grading");
            }
            case "quality" -> {
                var mode = Reconstruction.parse(draft.getProperty("reconstruction"));
                var upscaler = Upscaler.Backend.parse(draft.getProperty("upscaler"), mode);
                list.addBig(CycleButton.<Upscaler.Backend>builder(
                            b -> text("upscaler." + b.name().toLowerCase(Locale.ROOT)), upscaler)
                        .withValues(Upscaler.Backend.values()).withTooltip(this::upscalerHint)
                        .create(0, 0, 310, 20, text("upscaler"), (button, v) -> draft.setProperty("upscaler", v.name())));
                list.addBig(CycleButton.<Reconstruction>builder(
                            m -> text("mode." + m.name().toLowerCase(Locale.ROOT)), mode)
                        .withValues(Reconstruction.values()).withTooltip(this::resolutionHint)
                        .create(0, 0, 310, 20, text("mode"), (button, v) -> draft.setProperty("reconstruction", v.name())));
                var fg = FrameGen.Backend.parse(draft.getProperty("frameGen"));
                list.addBig(CycleButton.<FrameGen.Backend>builder(
                            b -> text("frameGen." + b.name().toLowerCase(Locale.ROOT)), fg)
                        .withValues(FrameGen.Backend.values()).withTooltip(this::frameGenHint)
                        .create(0, 0, 310, 20, text("frameGen"), (button, v) -> draft.setProperty("frameGen", v.name())));
                choice("frameGenMultiplier", "multiplier", 2, 3, 4);
                var reflex = Reflex.Mode.parse(draft.getProperty("reflex"));
                list.addBig(CycleButton.<Reflex.Mode>builder(
                            m -> text("reflex." + m.name().toLowerCase(Locale.ROOT)), reflex)
                        .withValues(Reflex.Mode.values())
                        .withTooltip(m -> Tooltip.create(hint("reflex." + m.name().toLowerCase(Locale.ROOT))))
                        .create(0, 0, 310, 20, text("reflex"), (button, v) -> draft.setProperty("reflex", v.name())));
                choice("denoise", "strength", 0, 1, 2);
                choice("samples", "", 1, 2, 4);
                slider("bounces", 1, 5, 1, "");
                slider("radius", 3, 32, 1, "");
                slider("sectionsPerFrame", 1, 32, 1, "");
                toggle("diagnostics");
            }
            case "lighting" -> {
                slider("shadowWidth", 0, 100, 1, "%");
                slider("sunShadowSmoothing", 0, 100, 1, "%");
                slider("celestialTilt", -80, 80, 1, "°");
                toggle("handLighting");
                toggle("firstPersonPlayer");
                toggle("stainedGlassTexture");
                toggle("rainPuddles");
                slider("puddleDistance",1,32,1,"");
            }
            case "water" -> {
                toggle("waterWaves");
                choice("waveDetail", "quality", 0, 1, 2);
                slider("waveStrength", 0, 200, 1, "%");
                slider("interactionStrength", 0, 300, 1, "%");
                slider("waveScale", 25, 400, 1, "%");
                slider("waveSpeed", 0, 300, 1, "%");
                slider("causticStrength", 0, 100, 1, "%");
                slider("causticDispersion", 0, 200, 1, "%");
            }
            case "clouds" -> {
                toggle("volumetricClouds");
                choice("cloudQuality", "quality", 0, 1, 2);
                slider("cloudCoverage", 0, 100, 1, "%");
                slider("cloudDensity", 0, 300, 1, "%");
                slider("cloudNoiseDensity", 25, 400, 1, "%");
                slider("cloudDetail", 1, 6, 1, "");
                slider("cloudHeight", 96, 3000, 4, "");
                slider("cloudThickness", 40, 2000, 5, "");
                slider("cloudSpeed", 0, 400, 1, "%");
                slider("cloudShadows", 0, 100, 1, "%");
            }
            case "grading" -> {
                gradingChoice("toneMap",Config.ToneMap.parse(draft.getProperty("toneMap")),Config.ToneMap.values());
                gradingChoice("autoExposure",Config.AutoExposure.parse(draft.getProperty("autoExposure")),Config.AutoExposure.values());
                slider("exposureTenths",-40,40,1," EV");
                slider("contrast",50,150,1,"%");
                slider("shadows",-100,100,1,"%");
                slider("highlights",-100,100,1,"%");
                slider("temperature",-100,100,1,"");
                slider("tint",-100,100,1,"");
                slider("hue",-180,180,1,"°");
                slider("saturation",0,200,1,"%");
                slider("vibrance",-100,100,1,"%");
                slider("redGain",0,200,1,"%");
                slider("greenGain",0,200,1,"%");
                slider("blueGain",0,200,1,"%");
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
        row.addChild(Button.builder(text("reset"), b -> {
            var defaults = Config.defaults().properties();
            defaults.remove("terrainMiB");
            defaults.remove("dynamicQuads");
            draft.putAll(defaults);
            b.setMessage(text("resetDone"));
        }).width(95).build());
        row.addChild(Button.builder(text("cancel"), b -> onClose()).width(85).build());
        save = row.addChild(Button.builder(text("apply"), b -> commit()).width(120).build());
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

    @Override public void removed() { /* The draft does not change vanilla options. */ }
}
