package dev.voxlumen;

import org.lwjgl.vulkan.VkDevice;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

/**
 * Loads the mod's thin AMD FidelityFX JNI bridge (voxlumen_fsr.dll) and invokes the dynamically
 * downloaded amd_fidelityfx_loader_vk.dll + upscaler / framegeneration DLLs.
 */
final class Ffx {
    private Ffx() {}
    private static final String LOADER_DLL = "amd_fidelityfx_loader_vk.dll";
    private static boolean bridgeLoaded;

    private static Path extractBridge(Path root, String name, String hash) throws IOException {
        Path file = root.resolve(name);
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && RuntimeLibraries.sha256(file).equals(hash)) {
            return file;
        }
        try (var stream = Ffx.class.getResourceAsStream("/voxlumen/win64/" + name)) {
            if (stream == null) throw new FileNotFoundException("Missing " + name + " in this build");
            Path temp = Files.createTempFile(root, "fsr-", ".part");
            try {
                Files.copy(stream, temp, StandardCopyOption.REPLACE_EXISTING);
                if (!RuntimeLibraries.sha256(temp).equals(hash)) {
                    throw new IOException("Binary checksum mismatch for " + name);
                }
                try {
                    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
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
            throw new IOException("AMD FidelityFX bridge requires Windows x64");
        }
        String bridgeHash;
        try (var in = Ffx.class.getResourceAsStream("/voxlumen/win64/fsr.sha256")) {
            if (in == null) throw new IOException("This build does not include the Windows FSR bridge");
            bridgeHash = new String(in.readAllBytes(), StandardCharsets.US_ASCII).trim();
        }
        if (!bridgeHash.matches("[0-9a-f]{64}")) throw new IOException("Invalid FSR bridge hash");
        Path dir = RuntimeLibraries.bridgeDirectory(gpu, "fsr", bridgeHash);
        Path bridge = extractBridge(dir, "voxlumen_fsr.dll", bridgeHash);
        System.load(bridge.toString());
        bridgeLoaded = true;
    }

    static String[] providers(VkDevice device, Gpu gpu) throws IOException {
        Path libDir = RuntimeLibraries.directory(gpu);
        if (!RuntimeLibraries.isInstalled(RuntimeLibraries.Pack.FSR, libDir)) return new String[0];
        ensureBridgeLoaded(gpu);
        return queryUpscalers(device.getPhysicalDevice().address(), device.address(),
                device.getCapabilities().vkGetDeviceProcAddr, libDir.resolve(LOADER_DLL).toString());
    }

    static long startUpscale(Gpu gpu, Reconstruction mode, int width, int height, FsrVersion version,
                             int[] outInfo, String[] outProvider) throws IOException {
        Path libDir = RuntimeLibraries.directory(gpu);
        if (!RuntimeLibraries.isInstalled(RuntimeLibraries.Pack.FSR, libDir)) {
            throw new IOException("AMD FSR runtime libraries not downloaded in " + libDir);
        }
        ensureBridgeLoaded(gpu);
        var d = gpu.d;
        var pd = d.getPhysicalDevice();
        String requested = version.resolve(gpu);
        return openUpscale(pd.address(), d.address(), d.getCapabilities().vkGetDeviceProcAddr,
                libDir.resolve(LOADER_DLL).toString(), requested, mode.fsr, width, height, outInfo, outProvider);
    }

    static long startFg(Gpu gpu, int width, int height, int renderW, int renderH, int vkFormat) throws IOException {
        Path libDir = RuntimeLibraries.directory(gpu);
        if (!RuntimeLibraries.isInstalled(RuntimeLibraries.Pack.FSR_FG, libDir)) {
            throw new IOException("AMD FSR-FG runtime libraries not downloaded in " + libDir);
        }
        ensureBridgeLoaded(gpu);
        var d = gpu.d;
        var pd = d.getPhysicalDevice();
        return openFg(pd.address(), d.address(), d.getCapabilities().vkGetDeviceProcAddr,
                libDir.resolve(LOADER_DLL).toString(), width, height, renderW, renderH, vkFormat);
    }

    static String pickDllFile(String title, String filterLabel, String initialDir) throws IOException {
        ensureBridgeLoaded(null);
        return nativePickDllFile(title, filterLabel, initialDir);
    }

    private static native String[] queryUpscalers(long physical, long device, long gdpa, String loaderPath);
    private static native long openUpscale(long physical, long device, long gdpa, String loaderPath, String requested,
                                           int qualityMode, int outWidth, int outHeight, int[] outInfo, String[] outProvider);
    static native void dispatchUpscale(long session, long cmd, long colorImg, long depthImg, long mvImg,
                                       long outImg, float jx, float jy, boolean reset, float deltaMs,
                                       float cameraNear, float cameraFar, float fovY, float sharpness);
    static native void releaseUpscale(long session);

    private static native long openFg(long physical, long device, long gdpa, String loaderPath,
                                      int outWidth, int outHeight, int renderW, int renderH, int vkFormat);
    static native void dispatchFg(long session, long cmd, long backbufferImg, long hudlessImg,
                                  long depthImg, long mvImg, long outInterpImg, int renderW, int renderH,
                                  float jx, float jy, float deltaMs, boolean reset,
                                  float cameraNear, float cameraFar, float fovY, float[] cameraVecs);
    static native void releaseFg(long session);
    private static native String nativePickDllFile(String title, String filterLabel, String initialDir);
}
