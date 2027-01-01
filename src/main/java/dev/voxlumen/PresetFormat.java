package dev.voxlumen;

import java.io.IOException;
import java.io.StringReader;
import java.util.List;
import java.util.Properties;
import java.util.TreeSet;

/** Portable .properties presets. The format version is independent of the mod and the live config. */
final class PresetFormat {
    private static final String VERSION_KEY = "voxlumen.presetVersion";
    private static final String CURRENT = "1";

    private PresetFormat() {}

    static final class UnsupportedVersion extends IllegalArgumentException {}

    static String encode(Config draft) {
        Properties values = draft.properties();
        var out = new StringBuilder("# VoxLumen preset\n").append(VERSION_KEY).append('=').append(CURRENT).append('\n');
        // Only scalar identifiers, enum names, booleans and decimal integers are written in v1.
        for (String key : new TreeSet<>(values.stringPropertyNames()))
            out.append(key).append('=').append(values.getProperty(key)).append('\n');
        return out.toString();
    }

    static Config decode(String raw, Config current) throws IOException {
        if (raw.indexOf('\0') >= 0) throw new IllegalArgumentException("NUL in preset");
        var input = new Properties() {
            boolean duplicate;
            @Override public synchronized Object put(Object key, Object value) {
                Object previous = super.put(key, value);
                if (previous != null) duplicate = true;
                return previous;
            }
        };
        input.load(new StringReader(raw.startsWith("\uFEFF") ? raw.substring(1) : raw));
        input.replaceAll((key, value) -> value.toString().strip());
        String version = (String) input.remove(VERSION_KEY);
        if (version != null && input.duplicate) throw new IllegalArgumentException("Duplicate preset key");
        migrate(input, version);

        var merged = current.properties();
        input.keySet().retainAll(merged.keySet());
        if (input.isEmpty()) throw new IllegalArgumentException("No known settings");
        merged.putAll(input);
        Config parsed = Config.parse(merged);
        var canonical = parsed.properties();
        // Startup tolerates broken settings. An explicit import must succeed as a whole.
        for (String key : input.stringPropertyNames())
            if (!canonical.getProperty(key).equalsIgnoreCase(input.getProperty(key)))
                throw new IllegalArgumentException("Invalid setting " + key);
        // Keep a partial edit linked exactly as it would be when cycling a single button.
        if (input.containsKey("upscaler") != input.containsKey("reconstruction")) {
            var quality = new QualityDraft(current);
            if (input.containsKey("upscaler")) quality.algorithm(parsed.upscaler());
            else quality.preset(parsed.reconstruction());
            canonical.setProperty("upscaler", quality.algorithm().name());
            canonical.setProperty("reconstruction", quality.preset().name());
        }
        new QualityDraft(Config.parse(canonical)).write(canonical);
        return Config.parse(canonical);
    }

    // Migrate before filtering keys or merging the draft. Future versions must keep the v1 reader.
    private static void migrate(Properties input, String version) {
        switch (version) {
            case null -> {
                String noise = input.getProperty("cloudNoiseDensity");
                if (noise != null && noise.matches("[1-3][0-9]{2}|400")) input.setProperty("cloudNoiseDensity", "100");
                String metering = input.getProperty("autoExposure");
                if ("true".equalsIgnoreCase(metering) || "false".equalsIgnoreCase(metering))
                    input.setProperty("autoExposure", Config.AutoExposure.parse(metering).name());
            }
            case "1" -> {}
            default -> {
                if (!version.matches("[1-9][0-9]*")) throw new IllegalArgumentException("Invalid preset version");
                throw new UnsupportedVersion();
            }
        }
        String lab = (String)input.remove("labPbr");
        if (lab != null && !input.containsKey("materialMode"))
            input.setProperty("materialMode", Config.MaterialMode.legacy(lab).name());
        if (!input.containsKey("shadowBlurStrength") &&
                (input.containsKey("shadowWidth") || input.containsKey("sunShadowSmoothing") ||
                        input.containsKey("shadowBlur") || input.containsKey("pcfShadows"))) {
            var legacyShadows = new Properties();
            for (String key : List.of("shadowWidth", "sunShadowSmoothing", "shadowBlur", "pcfShadows"))
                if (input.containsKey(key)) legacyShadows.setProperty(key, input.getProperty(key));
            input.setProperty("shadowBlurStrength", Integer.toString(Config.parse(legacyShadows).shadowBlurStrength()));
        }
        input.remove("shadowWidth");
        input.remove("sunShadowSmoothing");
        input.remove("shadowBlur");
        input.remove("pcfShadows");
    }
}
