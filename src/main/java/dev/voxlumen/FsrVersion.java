package dev.voxlumen;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.voxlumen.mixin.DeviceAccess;
import org.lwjgl.vulkan.VkDevice;

import java.io.IOException;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Settings persist a release line. Patch numbers and driver overrides come from the active Vulkan device. */
public enum FsrVersion {
    AUTO(""), FSR_2_3("2.3"), FSR_3_1("3.1"), FSR_4_0("4.0"), FSR_4_1("4.1");

    private final String line;
    private static final Pattern VERSION = Pattern.compile("(\\d+\\.\\d+)\\.(\\d{1,9})\\s*\\*?");
    private record Catalogue(long device, long generation, Map<FsrVersion, String> names) {}
    private static volatile Catalogue catalogue;

    FsrVersion(String line) { this.line = line; }

    public String key() { return "voxlumen.fsr_version." + name().toLowerCase(Locale.ROOT); }

    public String providerName() {
        var current = catalogue;
        return current == null ? null : current.names.get(this);
    }

    public static FsrVersion[] choices() {
        try {
            if (RenderSystem.getDevice() instanceof DeviceAccess front
                    && front.vl$backend() instanceof VulkanDevice device) {
                var names = discover(device.vkDevice(), null).names;
                return Arrays.stream(values()).filter(v -> v == AUTO || names.containsKey(v)).toArray(FsrVersion[]::new);
            }
        } catch (IllegalStateException | LinkageError unavailable) {
            // A menu preview may run without a renderer.
        }
        return new FsrVersion[]{AUTO};
    }

    private static synchronized Catalogue discover(VkDevice device, Gpu gpu) {
        long generation = RuntimeLibraries.generation();
        var current = catalogue;
        if (current != null && current.device == device.address() && current.generation == generation) return current;
        Map<FsrVersion, String> names;
        try {
            names = providers(Ffx.providers(device, gpu));
        } catch (IOException | RuntimeException | LinkageError e) {
            Config.LOG.warn("Cannot enumerate AMD FSR providers, only automatic selection is available", e);
            names = Map.of();
        }
        catalogue = new Catalogue(device.address(), generation, names);
        return catalogue;
    }

    String resolve(Gpu gpu) {
        if (this == AUTO) return null;
        String name = discover(gpu.d, gpu).names.get(this);
        if (name == null) {
            Config.LOG.warn("FSR {} is unavailable on this Vulkan device, using automatic selection", line);
        }
        return name;
    }

    static Map<FsrVersion, String> providers(String... reported) {
        var result = new EnumMap<FsrVersion, String>(FsrVersion.class);
        int[] patches = new int[values().length];
        for (String name : reported) {
            if (name == null) continue;
            var match = VERSION.matcher(name);
            if (!match.matches()) continue;
            for (var version : values()) {
                if (!version.line.equals(match.group(1))) continue;
                int patch = Integer.parseInt(match.group(2));
                int old = patches[version.ordinal()];
                if (!result.containsKey(version) || patch > old || patch == old && name.endsWith("*")) {
                    patches[version.ordinal()] = patch;
                    result.put(version, name);
                }
            }
        }
        return result;
    }
}
