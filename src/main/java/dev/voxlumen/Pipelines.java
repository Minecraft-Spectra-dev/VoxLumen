package dev.voxlumen;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.chat.Component;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.security.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Compiles the world programs away from the render thread. A cold driver needs many seconds for
 * them. The finished programs live in a Vulkan pipeline cache, so creating them again is immediate.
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
        next.worker.start();
    }

    /** True once creating the renderer no longer has to wait for the shader compiler. */
    public static boolean ready(VulkanDevice device) {
        start(device);
        return current.finished;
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
            for (var name : PROGRAMS) compile(layout, name);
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

    private void compile(long layout, String name) {
        if (cancelled) return;
        try {
            // Only the cached result is needed.
            vkDestroyPipeline(d, Gpu.pipeline(d, cache, layout, name), null);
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

    /** Drivers only check the header of cache data, so damaged content is rejected here. */
    static byte[] decode(byte[] raw, byte[] programs) {
        if (raw.length <= HEADER) return null;
        var in = ByteBuffer.wrap(raw);
        if (in.getInt() != MAGIC) return null;
        byte[] shaders = new byte[HASH], hash = new byte[HASH], data = new byte[raw.length - HEADER];
        in.get(shaders).get(hash).get(data);
        return MessageDigest.isEqual(shaders, programs) && MessageDigest.isEqual(hash, sha256().digest(data)) ? data : null;
    }

    static byte[] encode(byte[] data, byte[] programs) {
        return ByteBuffer.allocate(HEADER + data.length).putInt(MAGIC).put(programs)
                .put(sha256().digest(data)).put(data).array();
    }

    private long open() {
        byte[] data = null;
        try {
            if (Files.isRegularFile(file) && Files.size(file) <= MAX_BYTES) data = decode(Files.readAllBytes(file), programs);
        } catch (IOException e) {
            Config.LOG.warn("VoxLumen could not read {}", file, e);
        }
        ByteBuffer initial = data == null ? null : MemoryUtil.memAlloc(data.length).put(data).flip();
        try (var s = MemoryStack.stackPush()) {
            var out = s.callocLong(1);
            // A driver ignores data written by another driver version or GPU.
            Gpu.check(vkCreatePipelineCache(d, VkPipelineCacheCreateInfo.calloc(s).sType$Default().pInitialData(initial),
                    null, out), "pipeline cache");
            savedBytes = data == null ? 0 : data.length;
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
