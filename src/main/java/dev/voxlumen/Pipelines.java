package dev.voxlumen;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.chat.Component;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.security.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Prepare world pipelines on a worker, concurrently with the initial resource reload.
 * The first renderer takes ownership of the handles. Later worlds use the Vulkan cache.
 */
public final class Pipelines {
    /** The slowest program comes last, so the progress moves early on. */
    static final List<String> PROGRAMS = List.of("coverage", "refresh", "indirect", "local", "resolve", "exposure", "precipitation",
            "glare_source", "glare",
            "upscale", "clouds", "volumetric", "atmosphere", "wind", "water_light", "water_contact", "water_step", "water_normals",
            "water_focus", "water_filter", "water_volume", "air_primary", "shore", "torch", "lod_mesh", "trace", "trace_orbit");
    private static final int MAGIC = 0x564c5043, HASH = 32, HEADER = 4 + HASH * 2;
    private static final int MAX_BYTES = 256 << 20;
    private static volatile Pipelines current;

    private final VkDevice d;
    private final Path file;
    private final AtomicInteger done = new AtomicInteger();
    private final long[] handles = new long[PROGRAMS.size()];
    private final Thread worker;
    private volatile long cache;
    private volatile boolean cancelled, finished;
    private byte[] programs;
    private int savedBytes;

    private Pipelines(VkDevice device, Path file) {
        d = device;
        this.file = file;
        // One thread is enough. NVIDIA's driver compiles these programs one after another anyway.
        worker = new Thread(this::run, "VoxLumen shader compiler");
        worker.setDaemon(true);
        worker.setPriority(Thread.MIN_PRIORITY);
    }

    /** Render thread only. Repeated calls for the same device do nothing. */
    public static void start(VulkanDevice device) {
        if (current != null && current.d == device.vkDevice()) return;
        try {
            // Reject unsupported hardware before handing it any program.
            new Gpu(device.vkDevice(), device.graphicsQueue().queueFamilyIndex(), null, null);
        } catch (UnsupportedOperationException unsupported) {
            // The renderer repeats this check when a world opens and tells the player why.
            shutdown();
            var idle = new Pipelines(device.vkDevice(), null);
            idle.finished = true;
            current = idle;
            return;
        }
        start(device.vkDevice(), FabricLoader.getInstance().getGameDir().resolve(".fabric/voxlumen/pipelines.bin"));
    }

    static void start(VkDevice device, Path file) {
        shutdown();
        var next = new Pipelines(device, file);
        current = next;
        try {
            next.worker.start();
        } catch (RuntimeException unavailable) {
            next.finished = true;
            Config.LOG.warn("VoxLumen could not start the shader compiler", unavailable);
        }
    }

    /** True once creating the renderer no longer has to wait for the shader compiler. */
    public static boolean ready(VulkanDevice device) {
        start(device);
        return current.finished;
    }

    public static boolean pending() {
        var active = current;
        return active != null && !active.finished;
    }

    static void await() throws InterruptedException {
        var active = current;
        if (active != null) active.worker.join();
    }

    static int prepared() { return current == null ? 0 : current.done.get(); }

    /** Progress text while programs are still compiling, otherwise null. */
    public static Component status() {
        var active = current;
        return active == null || active.finished ? null
                : Component.translatable("voxlumen.shaders.preparing", active.done.get(), PROGRAMS.size());
    }

    // Both this worker and Kernels use Kernels.pipelineLayout(). Only the
    // named world programs have that layout. Upscalers and presentation
    // create their pipelines with different layouts and never claim these.
    static long take(VkDevice device, String name) {
        var active = current;
        if (active == null || active.d != device || !active.finished) return VK_NULL_HANDLE;
        int i = PROGRAMS.indexOf(name);
        if (i < 0) return VK_NULL_HANDLE;
        long handle = active.handles[i];
        active.handles[i] = VK_NULL_HANDLE;
        return handle;
    }

    static long cache(VkDevice device) {
        var active = current;
        return active != null && active.d == device ? active.cache : VK_NULL_HANDLE;
    }

    /** Must run before the device closes. A program already being compiled cannot be interrupted. */
    public static void shutdown() {
        var old = current;
        if (old == null) return;
        old.cancelled = true;
        boolean interrupted = false;
        while (old.worker.isAlive()) {
            try { old.worker.join(); }
            catch (InterruptedException e) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
        current = null;
        // Exiting from the title screen or during startup leaves unclaimed handles.
        for (long handle : old.handles) if (handle != VK_NULL_HANDLE) vkDestroyPipeline(old.d, handle, null);
        if (old.cache == VK_NULL_HANDLE) return;
        // Upscaling and frame generation add their own programs after the first save.
        old.save();
        vkDestroyPipelineCache(old.d, old.cache, null);
        old.cache = VK_NULL_HANDLE;
    }

    private void run() {
        long started = System.nanoTime(), descriptors = 0, layout = 0;
        try {
            programs = fingerprint();
            cache = open();
            descriptors = Kernels.descriptorLayout(d);
            layout = Kernels.pipelineLayout(d, descriptors);
            for (int i = 0; i < PROGRAMS.size() && !cancelled; i++) compile(layout, i);
            if (!cancelled) {
                save();
                Config.LOG.info("VoxLumen prepared {} of {} shader programs in {} ms", done.get(), PROGRAMS.size(),
                        (System.nanoTime() - started) / 1_000_000);
            }
        } catch (IOException | RuntimeException | LinkageError e) {
            // The renderer then compiles what is missing itself and reports any real failure.
            Config.LOG.warn("VoxLumen could not prepare its shader programs", e);
        } finally {
            if (layout != 0) vkDestroyPipelineLayout(d, layout, null);
            if (descriptors != 0) vkDestroyDescriptorSetLayout(d, descriptors, null);
            finished = true;
        }
    }

    private void compile(long layout, int i) {
        String name = PROGRAMS.get(i);
        try {
            handles[i] = Gpu.pipeline(d, cache, layout, name);
            done.incrementAndGet();
        } catch (RuntimeException e) {
            Config.LOG.warn("VoxLumen could not prepare shader {}", name, e);
        }
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static byte[] fingerprint() throws IOException {
        var digest = sha256();
        for (var name : PROGRAMS) digest.update(Gpu.program(name));
        return digest.digest();
    }

    record Seed(byte[] data, boolean samePrograms) {}

    // This file is only a driver hint. Even after a shader edit, Vulkan can
    // reuse unaffected entries when creating pipelines from the current SPIR-V.
    static Seed decode(byte[] raw, byte[] programs, VkPhysicalDeviceProperties device) {
        if (raw.length < HEADER + VkPipelineCacheHeaderVersionOne.SIZEOF || raw.length > MAX_BYTES) return null;
        var in = ByteBuffer.wrap(raw);
        if (in.getInt() != MAGIC) return null;
        byte[] shaders = new byte[HASH], hash = new byte[HASH];
        in.get(shaders).get(hash);
        boolean same = MessageDigest.isEqual(shaders, programs);
        // Periodically shed stale entries rather than accumulating every past build.
        if (!same && raw.length > MAX_BYTES / 2) return null;
        var header = in.slice().order(ByteOrder.LITTLE_ENDIAN);
        if (header.getInt() != VkPipelineCacheHeaderVersionOne.SIZEOF
                || header.getInt() != VK_PIPELINE_CACHE_HEADER_VERSION_ONE
                || header.getInt() != device.vendorID() || header.getInt() != device.deviceID()
                || !header.slice(16, VK_UUID_SIZE).equals(device.pipelineCacheUUID())) return null;
        byte[] data = new byte[in.remaining()];
        in.get(data);
        return MessageDigest.isEqual(hash, sha256().digest(data)) ? new Seed(data, same) : null;
    }

    static byte[] encode(byte[] data, byte[] programs) {
        return ByteBuffer.allocate(HEADER + data.length).putInt(MAGIC).put(programs)
                .put(sha256().digest(data)).put(data).array();
    }

    private long open() {
        ByteBuffer initial = null;
        try (var s = MemoryStack.stackPush()) {
            try {
                if (Files.isRegularFile(file) && Files.size(file) <= MAX_BYTES) {
                    var device = VkPhysicalDeviceProperties.malloc(s);
                    vkGetPhysicalDeviceProperties(d.getPhysicalDevice(), device);
                    var seed = decode(Files.readAllBytes(file), programs, device);
                    if (seed != null) {
                        initial = MemoryUtil.memAlloc(seed.data.length).put(seed.data).flip();
                        if (seed.samePrograms) savedBytes = seed.data.length;
                    }
                }
            } catch (IOException e) {
                Config.LOG.warn("VoxLumen could not read {}", file, e);
            }
            var out = s.callocLong(1);
            var info = VkPipelineCacheCreateInfo.calloc(s).sType$Default().pInitialData(initial);
            int result = vkCreatePipelineCache(d, info, null, out);
            if (result != VK_SUCCESS && initial != null) {
                Config.LOG.warn("VoxLumen driver rejected its pipeline cache ({}), retrying without it", result);
                savedBytes = 0;
                result = vkCreatePipelineCache(d, info.pInitialData(null), null, out);
            }
            Gpu.check(result, "pipeline cache");
            return out.get(0);
        } finally {
            if (initial != null) MemoryUtil.memFree(initial);
        }
    }

    private void save() {
        ByteBuffer data = null;
        try (var s = MemoryStack.stackPush()) {
            var size = s.callocPointer(1);
            Gpu.check(vkGetPipelineCacheData(d, cache, size, null), "pipeline cache size");
            if (size.get(0) <= 0 || size.get(0) > MAX_BYTES - HEADER || size.get(0) == savedBytes) return;
            data = MemoryUtil.memAlloc((int) size.get(0));
            Gpu.check(vkGetPipelineCacheData(d, cache, size, data), "pipeline cache data");
            byte[] bytes = new byte[(int) size.get(0)];
            data.get(bytes);
            Files.createDirectories(file.getParent());
            var temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(temp, encode(bytes, programs));
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            savedBytes = bytes.length;
        } catch (IOException | RuntimeException e) {
            Config.LOG.warn("VoxLumen could not save {}", file, e);
        } finally {
            if (data != null) MemoryUtil.memFree(data);
        }
    }
}
