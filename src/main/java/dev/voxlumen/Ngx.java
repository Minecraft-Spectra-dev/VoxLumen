package dev.voxlumen;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import org.lwjgl.vulkan.VK;

/**
 * Loads the mod's thin JNI bridge (voxlumen_ngx.dll) and points NVIDIA NGX at the runtime library
 * directory where nvngx_dlss.dll / nvngx_dlssd.dll / nvngx_dlssg.dll are downloaded on demand.
 */
final class Ngx {
    private Ngx() {}
    static final int KIND_DLSS_SR = 0;
    static final int KIND_DLSS_RR = 1;
    private static boolean bridgeLoaded;
    private static final String SR_NAME = "nvngx_dlss.dll";
    private static final String SR_HASH = "d00b5b0ab29c3ca101b70c3a5ecb3a01b7ef33766a3383a28a18623083e6123e";

    static boolean hasBundledSr() {
        return Ngx.class.getResource("/voxlumen/win64/" + SR_NAME) != null;
    }

    static void installBundledSr(Path dir) throws IOException {
        if (!hasBundledSr() || Files.exists(dir.resolve(SR_NAME), LinkOption.NOFOLLOW_LINKS)) return;
        extractBinary(Files.createDirectories(dir), SR_NAME, SR_HASH, false);
    }

    private static Path extractBinary(Path root, String name, String hash, boolean replace) throws IOException {
        Path file = root.resolve(name);
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && RuntimeLibraries.sha256(file).equals(hash)) {
            return file;
        }
        try (var stream = Ngx.class.getResourceAsStream("/voxlumen/win64/" + name)) {
            if (stream == null) throw new FileNotFoundException("Missing " + name + " in this build");
            Path temp = Files.createTempFile(root, "ngx-", ".part");
            try {
                Files.copy(stream, temp, StandardCopyOption.REPLACE_EXISTING);
                if (!RuntimeLibraries.sha256(temp).equals(hash)) {
                    throw new IOException("Binary checksum mismatch for " + name);
                }
                try {
                    if (replace) Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
                    else Files.move(temp, file);
                } catch (IOException moveErr) {
                    if (Files.isRegularFile(file) && RuntimeLibraries.sha256(file).equals(hash)) return file;
                    throw moveErr;
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        return file;
    }

    private static synchronized void ensureBridgeLoaded(Gpu gpu) throws IOException {
        if (bridgeLoaded) return;
        if (!System.getProperty("os.name").startsWith("Windows") ||
                !("amd64".equals(System.getProperty("os.arch")) || "x86_64".equals(System.getProperty("os.arch")))) {
            throw new IOException("NVIDIA NGX bridge requires Windows x64");
        }
        String bridgeHash;
        try (var in = Ngx.class.getResourceAsStream("/voxlumen/win64/ngx.sha256")) {
            if (in == null) throw new IOException("This build does not include the Windows NGX bridge");
            bridgeHash = new String(in.readAllBytes(), StandardCharsets.US_ASCII).trim();
        }
        if (!bridgeHash.matches("[0-9a-f]{64}")) throw new IOException("Invalid NGX bridge hash");
        Path dir = RuntimeLibraries.bridgeDirectory(gpu, "ngx", bridgeHash);
        Path bridge = extractBinary(dir, "voxlumen_ngx.dll", bridgeHash, true);
        System.load(bridge.toString());
        bridgeLoaded = true;
    }

    private static void checkCommonExtensions(Gpu gpu) throws IOException {
        var caps = gpu.d.getCapabilities();
        if (!caps.VK_NVX_binary_import || !caps.VK_NVX_image_view_handle ||
            !caps.VK_KHR_buffer_device_address || !caps.VK_KHR_push_descriptor) {
            throw new IOException("Required NVIDIA NGX Vulkan extensions unavailable");
        }
    }

    static long startUpscale(Gpu gpu, Upscaler.Backend backend, Reconstruction mode,
                             int width, int height, int[] size) throws IOException {
        checkCommonExtensions(gpu);
        RuntimeLibraries.Pack pack = backend == Upscaler.Backend.DLSS_RR
                ? RuntimeLibraries.Pack.DLSS_RR
                : RuntimeLibraries.Pack.DLSS;
        Path libDir = RuntimeLibraries.directory(gpu);
        if (pack == RuntimeLibraries.Pack.DLSS) installBundledSr(libDir);
        if (!RuntimeLibraries.isInstalled(pack, libDir)) {
            throw new IOException(pack.name() + " runtime library not downloaded in " + libDir);
        }
        ensureBridgeLoaded(gpu);
        var d = gpu.d;
        var pd = d.getPhysicalDevice();
        var instance = pd.getInstance();
        var provider = VK.getFunctionProvider();
        int kind = backend == Upscaler.Backend.DLSS_RR ? KIND_DLSS_RR : KIND_DLSS_SR;
        return open(instance.address(), pd.address(), d.address(),
                provider.getFunctionAddress("vkGetInstanceProcAddr"),
                d.getCapabilities().vkGetDeviceProcAddr,
                libDir.toString(), kind, mode.ngx, width, height, size);
    }

    static long startFg(Gpu gpu, int width, int height, int renderW, int renderH,
                        int vkFormat, int[] outMaxMultiFrame) throws IOException {
        checkCommonExtensions(gpu);
        var caps = gpu.d.getCapabilities();
        if (!caps.VK_NV_optical_flow) {
            throw new IOException("VK_NV_optical_flow extension unavailable (RTX 40/50 required for DLSS-FG)");
        }
        Path libDir = RuntimeLibraries.directory(gpu);
        if (!RuntimeLibraries.isInstalled(RuntimeLibraries.Pack.DLSS_FG, libDir)) {
            throw new IOException("DLSS_FG runtime library (nvngx_dlssg.dll) not downloaded in " + libDir);
        }
        ensureBridgeLoaded(gpu);
        var d = gpu.d;
        var pd = d.getPhysicalDevice();
        var instance = pd.getInstance();
        var provider = VK.getFunctionProvider();
        return openFg(instance.address(), pd.address(), d.address(),
                provider.getFunctionAddress("vkGetInstanceProcAddr"),
                d.getCapabilities().vkGetDeviceProcAddr,
                libDir.toString(), width, height, renderW, renderH, vkFormat, outMaxMultiFrame);
    }

    private static native long open(long instance, long physical, long device, long gipa, long gdpa,
                                    String path, int kind, int preset, int outWidth, int outHeight, int[] size);
    static native void evaluate(long session, long cmd, long[] images, float jx, float jy,
                                boolean reset, float millis);
    static native void evaluateRr(long session, long cmd, long[] images, float[] worldToView,
                                  float[] viewToClip, float jx, float jy, boolean reset, float millis);
    static native void release(long session);

    private static native long openFg(long instance, long physical, long device, long gipa, long gdpa,
                                      String path, int outWidth, int outHeight, int renderW, int renderH,
                                      int vkFormat, int[] outMaxMultiFrame);
    static native void evaluateFg(long session, long cmd, long[] images, float[] matrices, float[] camera,
                                  int multiFrameCount, int multiFrameIndex, boolean reset);
    static native void releaseFg(long session);
}
