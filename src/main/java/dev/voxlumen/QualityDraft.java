package dev.voxlumen;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** Linked choices shared by both menus. Only edit the UI draft, never the active renderer. */
final class QualityDraft {
    private Upscaler.Backend lastAlgorithm = Upscaler.Backend.DLSS;
    private Reconstruction lastPreset = Reconstruction.QUALITY;
    private int dlssMultiplier;
    private Upscaler.Backend algorithm;
    private Reconstruction preset;
    private FrameGen.Backend generator;

    QualityDraft(Config config) {
        this(config.upscaler(), config.reconstruction(), config.frameGen(), config.frameGenMultiplier());
    }

    QualityDraft(Upscaler.Backend algorithm, Reconstruction preset, FrameGen.Backend generator, int multiplier) {
        this.generator = generator;
        dlssMultiplier = multiplier;
        if (algorithm != Upscaler.Backend.NATIVE) lastAlgorithm = algorithm;
        if (preset != Reconstruction.NATIVE) lastPreset = preset;
        boolean nativeMode = algorithm == Upscaler.Backend.NATIVE || preset == Reconstruction.NATIVE;
        this.algorithm = nativeMode ? Upscaler.Backend.NATIVE : algorithm;
        this.preset = nativeMode ? Reconstruction.NATIVE : preset;
    }

    Upscaler.Backend algorithm() { return algorithm; }
    Reconstruction preset() { return preset; }
    FrameGen.Backend generator() { return generator; }
    int multiplier() { return generator == FrameGen.Backend.FSR_FG ? 2 : dlssMultiplier; }
    boolean variableMultiplier() { return generator == FrameGen.Backend.DLSS_FG; }

    void algorithm(Upscaler.Backend value) {
        if (value != Upscaler.Backend.NATIVE) lastAlgorithm = value;
        algorithm = value;
        preset = value == Upscaler.Backend.NATIVE ? Reconstruction.NATIVE : lastPreset;
    }

    void preset(Reconstruction value) {
        if (value != Reconstruction.NATIVE) lastPreset = value;
        preset = value;
        algorithm = value == Reconstruction.NATIVE ? Upscaler.Backend.NATIVE : lastAlgorithm;
    }

    void generator(FrameGen.Backend value) { generator = value; }
    void multiplier(int value) { if (variableMultiplier()) dlssMultiplier = value; }

    void write(Properties options) {
        options.setProperty("upscaler", algorithm.name());
        options.setProperty("reconstruction", preset.name());
        options.setProperty("frameGen", generator.name());
        options.setProperty("frameGenMultiplier", Integer.toString(multiplier()));
    }

    List<RuntimeLibraries.Pack> missing() {
        var result = new ArrayList<RuntimeLibraries.Pack>(2);
        if (algorithm.library != null && !RuntimeLibraries.isInstalled(algorithm.library)) result.add(algorithm.library);
        if (generator.library != null && !RuntimeLibraries.isInstalled(generator.library)) result.add(generator.library);
        return List.copyOf(result);
    }

    RenderSize estimate(int width, int height) {
        // FSR Balanced uses 1/1.7 rather than the approximate 58% DLSS preset.
        if (algorithm == Upscaler.Backend.FSR && preset == Reconstruction.BALANCED) {
            return new RenderSize(Math.max(1, (int) Math.round(width / 1.7)), Math.max(1, (int) Math.round(height / 1.7)));
        }
        return preset.estimate(width, height);
    }
}
