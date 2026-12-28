package dev.voxlumen;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** The host passes its selected Path back unchanged. Built-in entries never need a writable copy. */
enum BuiltinPreset {
    HIGH("High"), LOW("Low");

    final Path entry;
    final String key;

    BuiltinPreset(String name) {
        entry = Path.of("voxlumen", "presets", "VoxLumen-preset-" + name + ".properties");
        key = "preset." + name.toLowerCase(java.util.Locale.ROOT);
    }

    Config load() throws IOException {
        try (var in = BuiltinPreset.class.getResourceAsStream("/voxlumen/presets/" + entry.getFileName())) {
            if (in == null) throw new IOException("Missing built-in preset " + entry);
            return PresetFormat.decode(new String(in.readAllBytes(), StandardCharsets.UTF_8), Config.defaults());
        }
    }

    static BuiltinPreset selected(Path path) {
        for (var preset : values()) if (preset.entry.equals(path)) return preset;
        return null;
    }

    private static boolean reserved(Path file) {
        String name = file.getFileName().toString();
        if (name.equalsIgnoreCase("VoxLumen-preset-Higt.properties")) return true;
        for (var preset : values()) {
            if (name.equalsIgnoreCase(preset.entry.getFileName().toString())) return true;
        }
        return false;
    }

    static boolean protectedTarget(Path target, Path live) throws IOException {
        if (!reserved(target)) return false;
        Path dir = live.resolveSibling("voxlumen").resolve("presets");
        return dir.equals(target.getParent()) || (Files.exists(dir) && Files.exists(target.getParent())
                && Files.isSameFile(dir, target.getParent()));
    }

    static List<Path> listing(List<Path> local, boolean export) {
        var result = new ArrayList<Path>();
        if (!export) for (var preset : values()) result.add(preset.entry);
        for (var path : local) if (!reserved(path)) result.add(path);
        return List.copyOf(result);
    }
}
