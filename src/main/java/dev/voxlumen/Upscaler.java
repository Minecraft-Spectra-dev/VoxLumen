package dev.voxlumen;

import org.lwjgl.vulkan.VkCommandBuffer;
import java.util.Locale;

/** Unified abstraction for DLSS Super Resolution, DLSS Ray Reconstruction and AMD FSR. */
public interface Upscaler extends AutoCloseable {
    enum Backend {
        NATIVE(null, "Native"),
        DLSS(RuntimeLibraries.Pack.DLSS, "NVIDIA DLSS"),
        DLSS_RR(RuntimeLibraries.Pack.DLSS_RR, "NVIDIA DLSS-RR"),
        FSR(RuntimeLibraries.Pack.FSR, "AMD FSR");

        final RuntimeLibraries.Pack library;
        final String label;

        Backend(RuntimeLibraries.Pack library, String label) {
            this.library = library;
            this.label = label;
        }

        String key() {
            return "voxlumen.upscaler." + name().toLowerCase(Locale.ROOT);
        }

        static Backend parse(String value, Reconstruction legacyMode) {
            if (value != null && !value.isBlank()) {
                try { return valueOf(value.strip().toUpperCase(Locale.ROOT)); }
                catch (IllegalArgumentException ignored) {}
            }
            return legacyMode == Reconstruction.NATIVE ? NATIVE : DLSS;
        }
    }

    RenderSize input();
    Backend backend();
    int jitterPhases();
    boolean isRayReconstruction();
    boolean active();
    boolean available();
    String label();
    StorageImage depthImage();
    StorageImage motionImage();
    boolean record(VkCommandBuffer cmd, Frame frame, View view, boolean reset);
    @Override void close();
}
