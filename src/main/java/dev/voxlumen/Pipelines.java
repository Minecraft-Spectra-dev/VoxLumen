package dev.voxlumen;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import net.fabricmc.loader.api.FabricLoader;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.security.*;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Prepare world pipelines on a worker, concurrently with the initial resource reload.
 * The first renderer takes ownership of the handles. Later worlds use the Vulkan cache.
 */
public final class Pipelines {
    // Stable fingerprint order. The compiler schedules by module size.
    static final List<String> PROGRAMS = List.of("coverage", "refresh", "indirect", "indirect_rr", "indirect_native", "indirect_open", "indirect_open_dense", "local", "resolve", "exposure", "precipitation",
            "glare_source", "glare", "reflection_light",
            "shadow_bounds", "shadow_mark", "shadow_visibility", "indirect_cells", "reflection_cells", "reflection_order",
            "trace_layers", "trace_sheltered", "trace_mirror", "mirror_links", "beam_list", "beam_light", "reflection_gather", "indirect_beams",
            "upscale", "clouds", "fog", "volumetric", "volume_sites", "volume_light", "scatter_cells", "atmosphere", "wind", "water_light", "water_contact", "water_step", "water_wake", "water_normals",
            "water_focus", "water_filter", "water_volume", "water_volume_grid", "air_primary", "air_primary_native", "shore", "shore_rr", "shore_native", "shore_dense", "torch", "lod_mesh", "trace", "trace_native", "trace_orbit", "trace_rr");
    private static final int MAGIC = 0x564c5043, HASH = 32, HEADER = 4 + HASH * 2;
    private static final int MAX_BYTES = 256 << 20;
    private static volatile Pipelines current;

    private final VkDevice d;
    private final Path file;
    private final AtomicInteger done = new AtomicInteger();
    private final AtomicInteger compiling = new AtomicInteger();
    private final long[] handles = new long[PROGRAMS.size()];
    private final Thread worker;
    private volatile long cache;
    private volatile boolean cancelled, finished;
    private long layout;
    private byte[] programs;
    private int savedBytes;

    private Pipelines(VkDevice device, Path file) {
        d = device;
        this.file = file;
        worker = new Thread(this::run, "VoxLumen shader compiler");
        worker.setDaemon(true);
        worker.setPriority(Thread.NORM_PRIORITY - 1);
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

    /** Cache reads, pipeline reuse and final serialization must not claim the loading screen. */
    public static boolean compiling() {
        var active = current;
        return active != null && !active.cancelled && !active.finished && active.compiling.get() != 0;
    }

    static void await() throws InterruptedException {
        var active = current;
        if (active != null) active.worker.join();
    }

    static int prepared() {
        var active = current;
        return active == null ? 0 : active.done.get();
    }

    // Vulkan 1.2 devices without maintenance4 can require the original
    // layout for the lifetime of the pipelines. Transfer it to the first renderer.
    static long takeLayout(VkDevice device) {
        var active = current;
        if (active == null || active.d != device || !active.finished) return VK_NULL_HANDLE;
        long layout = active.layout;
        active.layout = VK_NULL_HANDLE;
        return layout;
    }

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
        if (old.layout != VK_NULL_HANDLE) vkDestroyPipelineLayout(old.d, old.layout, null);
        if (old.cache == VK_NULL_HANDLE) return;
        // Upscaling and frame generation add their own programs after the first save.
        old.save();
        vkDestroyPipelineCache(old.d, old.cache, null);
        old.cache = VK_NULL_HANDLE;
    }

    private void run() {
        long started = System.nanoTime(), descriptors = 0;
        try {
            var code = new byte[PROGRAMS.size()][];
            var digest = sha256();
            for (int i = 0; i < code.length; i++) {
                if (cancelled) return;
                code[i] = Gpu.program(PROGRAMS.get(i));
                digest.update(code[i]);
            }
            programs = digest.digest();
            cache = open();
            descriptors = Kernels.descriptorLayout(d);
            layout = Kernels.pipelineLayout(d, descriptors);
            compile(code);
            if (!cancelled) {
                save();
                Config.LOG.info("VoxLumen prepared {} of {} shader programs in {} ms", done.get(), PROGRAMS.size(),
                        (System.nanoTime() - started) / 1_000_000);
            }
        } catch (IOException | RuntimeException | LinkageError e) {
            // The renderer then compiles what is missing itself and reports any real failure.
            Config.LOG.warn("VoxLumen could not prepare its shader programs", e);
        } finally {
            if (descriptors != 0) vkDestroyDescriptorSetLayout(d, descriptors, null);
            finished = true;
        }
    }

    private void compile(byte[][] code) {
        int workers = Math.clamp(Runtime.getRuntime().availableProcessors() - 1, 1, 3);
        boolean probe = d.getCapabilities().VK_EXT_pipeline_creation_cache_control;
        if (savedBytes > 0 || workers == 1 || !probe) {
            for (int i = 0; i < code.length && !cancelled; i++) prepare(i, code[i], probe);
            return;
        }

        // Concurrent first-time vkCreateComputePipelines calls can produce ray
        // queries that miss every triangle on NVIDIA 621.47. A cache hit does
        // not initialize the compiler. Finish one actual compilation first.
        var order = new Integer[code.length];
        Arrays.setAll(order, i -> i);
        Arrays.sort(order, (a, b) -> Integer.compare(code[b].length, code[a].length));
        int remaining = order.length;
        while (remaining > 0 && !cancelled) {
            int i = order[--remaining];
            if (prepare(i, code[i], true)) break;
        }
        if (remaining == 0 || cancelled) return;

        // Start the largest remaining jobs first and join before saving the cache.
        var factory = Thread.ofPlatform().daemon().priority(worker.getPriority()).name("VoxLumen pipeline ", 1).factory();
        try (var pool = Executors.newFixedThreadPool(workers, factory)) {
            for (int j = 0; j < remaining; j++) {
                int i = order[j];
                pool.execute(() -> { if (!cancelled) prepare(i, code[i], true); });
            }
        }
    }

    // Only a successful cache miss initializes the driver for parallel
    // compilation. A valid on-disk cache can contain just part of the set.
    private boolean prepare(int i, byte[] code, boolean probe) {
        if (probe && compile(i, code, true)) return false;
        if (cancelled) return false;
        // Without cache control the driver cannot report individual misses.
        boolean cold = probe || savedBytes == 0;
        if (cold) compiling.incrementAndGet();
        try {
            return compile(i, code, false);
        } finally {
            if (cold) compiling.decrementAndGet();
        }
    }

    private boolean compile(int i, byte[] code, boolean cachedOnly) {
        String name = PROGRAMS.get(i);
        try {
            long start = System.nanoTime();
            handles[i] = Gpu.pipeline(d, cache, layout, name, code, cachedOnly);
            if (handles[i] == VK_NULL_HANDLE) return false;
            done.incrementAndGet();
            long ms = (System.nanoTime() - start) / 1_000_000;
            if (ms >= 1000) Config.LOG.info("VoxLumen prepared shader {} in {} ms", name, ms);
            return true;
        } catch (RuntimeException e) {
            Config.LOG.warn("VoxLumen could not prepare shader {}", name, e);
            return false;
        }
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    // Keep the on-disk cache scoped to a single shader set and driver.
    static byte[] decode(byte[] raw, byte[] programs, VkPhysicalDeviceProperties device) {
        if (raw.length < HEADER + VkPipelineCacheHeaderVersionOne.SIZEOF || raw.length > MAX_BYTES) return null;
        var in = ByteBuffer.wrap(raw);
        if (in.getInt() != MAGIC) return null;
        byte[] shaders = new byte[HASH], hash = new byte[HASH];
        in.get(shaders).get(hash);
        if (!MessageDigest.isEqual(shaders, programs)) return null;
        var header = in.slice().order(ByteOrder.LITTLE_ENDIAN);
        if (header.getInt() != VkPipelineCacheHeaderVersionOne.SIZEOF
                || header.getInt() != VK_PIPELINE_CACHE_HEADER_VERSION_ONE
                || header.getInt() != device.vendorID() || header.getInt() != device.deviceID()
                || !header.slice(16, VK_UUID_SIZE).equals(device.pipelineCacheUUID())) return null;
        byte[] data = new byte[in.remaining()];
        in.get(data);
        return MessageDigest.isEqual(hash, sha256().digest(data)) ? data : null;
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
                        initial = MemoryUtil.memAlloc(seed.length).put(seed).flip();
                        savedBytes = seed.length;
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
        // Shutdown may interrupt a cold compile. Keep the last complete file.
        if (done.get() != PROGRAMS.size()) return;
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
