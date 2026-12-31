package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.vulkan.VK12.*;

/** Extra work only for layered water with a dense local light list. The mirror
 * paths and their shadow rays have disjoint lifetimes and share one allocation. */
final class LayeredReflections implements AutoCloseable {
    // Four dispatches and the surface box header. Once all mirror paths
    // are consumed the tail holds rectangle indices for nearby shadows.
    static final int HEADER = 96, PATH = 80, LIMIT = 128 << 20;
    static final int ROW_SLOTS = 128;
    private final Gpu gpu;
    private final long layout;
    private long primary, sheltered, mirror, link, select, shade, gather, indirectProgram;
    private Gpu.Buffer work;
    private boolean active, failed;
    private int idle;

    LayeredReflections(Gpu gpu, long layout) {
        this.gpu = gpu;
        this.layout = layout;
        try {
            primary = gpu.pipeline(layout, "trace_layers");
            mirror = gpu.pipeline(layout, "trace_mirror");
            link = gpu.pipeline(layout, "mirror_links");
            select = gpu.pipeline(layout, "beam_list");
            shade = gpu.pipeline(layout, "beam_light");
            gather = gpu.pipeline(layout, "reflection_gather");
        } catch (RuntimeException ex) {
            disable(ex);
            return;
        }
        try {
            sheltered = gpu.pipeline(layout, "trace_sheltered");
        } catch (RuntimeException ex) {
            Config.LOG.warn("Sheltered water path unavailable, using general layered reflections", ex);
        }
        try {
            indirectProgram = gpu.pipeline(layout, "indirect_beams");
        } catch (RuntimeException ex) {
            Config.LOG.warn("Diffuse light queue unavailable, using per-pixel light queries", ex);
        }
    }

    static int bytes(int receivers) {
        return (int) Math.min(LIMIT, HEADER + 96L * receivers);
    }

    // Reserve at most 1/16 of the allocation for candidate faces. A row
    // is 128 uvec4 entries. No additional device allocation is needed.
    static int faceRows(int bytes) {
        return (bytes - HEADER) / (16 * ROW_SLOTS * 16);
    }

    static int beamSlots(int bytes) {
        return (bytes - HEADER) / 16 - ROW_SLOTS * faceRows(bytes);
    }

    boolean active() { return active; }

    private void disable(RuntimeException ex) {
        failed = true;
        Config.LOG.warn("Layered reflections unavailable, tracing reflections inline", ex);
    }

    boolean prepare(boolean layered, int receivers) {
        active = false;
        if (!layered || failed || receivers == 0) {
            if (work != null && ++idle >= 64) {
                gpu.later(work::close);
                work = null;
            }
            return false;
        }
        idle = 0;
        int bytes = bytes(receivers);
        if (beamSlots(bytes) <= receivers) return false;
        if (work == null || work.bytes < bytes) {
            try {
                var buffer = gpu.buffer(bytes, Gpu.STORAGE | Gpu.COPY | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT);
                if (work != null) gpu.later(work::close);
                work = buffer;
            } catch (RuntimeException ex) {
                disable(ex);
                return false;
            }
        }
        active = true;
        return true;
    }

    // Shares the transfer barriers around LightingWork.beginReflections.
    void initializeCells(VkCommandBuffer cmd, MemoryStack s, long queue, int offset, LightVisibility visibility) {
        if (!active) {
            // A turn can leave indoor shadow cells enabled after the
            // layered path stopped. Never carry over its work address.
            vkCmdUpdateBuffer(cmd, queue, offset, s.ints(0, 2, 1, 0, 0, 0, 0, 0));
            return;
        }
        vkCmdUpdateBuffer(cmd, queue, offset, s.ints(0, 2, 1, 0,
                (int)work.address, (int)(work.address >>> 32),
                (work.bytes - HEADER) / PATH, beamSlots(work.bytes)));
        // The four indirect dispatches start empty. A single failing
        // pixel can request the retry pass without retracing any others.
        var header = s.malloc(HEADER);
        header.asIntBuffer().put(s.ints(0, 16, 1, 0, 0, 1, 1, 0, 0, 16, 1, 0, 0, 16, 1, 0));
        visibility.writeFaces(header.position(64), faceRows(work.bytes));
        vkCmdUpdateBuffer(cmd, work.handle, 0, header.flip());
    }

    private static void indirect(VkCommandBuffer cmd, long shader, long buffer, int offset) {
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, shader);
        vkCmdDispatchIndirect(cmd, buffer, offset);
    }

    static boolean sheltered(SkyOcclusion sky, int flags, int strikes) {
        int vanilla = Frame.VANILLA_FIRE | Frame.VANILLA_LAVA;
        return strikes == 0 && (flags & vanilla) == vanilla && sky != null && sky.deepCover();
    }

    void trace(VkCommandBuffer cmd, RenderSize size, long original, boolean covered) {
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, covered && sheltered != 0 ? sheltered : primary);
        vkCmdDispatch(cmd, Math.ceilDiv(size.width(), 8), Math.ceilDiv(size.height(), 8), 1);
        Kernels.queueReady(cmd);
        indirect(cmd, mirror, work.handle, 0);
        Kernels.next(cmd);
        indirect(cmd, link, work.handle, 0);
        Kernels.next(cmd);
        try (var s = MemoryStack.stackPush()) {
            // Only pixels explicitly tagged by the primary pass are retraced.
            vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 12, s.ints(1));
            indirect(cmd, original, work.handle, 16);
            vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 12, s.ints(0));
        }
    }

    long lighting(VkCommandBuffer cmd, long queue, long original) {
        if (!active) return original;
        indirect(cmd, select, queue, 0);
        Kernels.queueReady(cmd);
        indirect(cmd, shade, work.handle, 32);
        Kernels.next(cmd);
        return gather;
    }

    static boolean fitsDiffuse(int slots, int pixels) {
        // Keep room for all light masks, four packed spans per uvec4,
        // and at least four results per pixel before starting a batch.
        return 5L*pixels + Math.ceilDiv(pixels, 4) <= slots;
    }

    long diffuse(VkCommandBuffer cmd, RenderSize size, long original) {
        if (!active || indirectProgram == 0 || !fitsDiffuse(beamSlots(work.bytes), size.width()*size.height())) return original;
        // The last receiver has consumed its reflection. Use the same
        // storage again, this time with each primary pixel's temporal seed.
        try (var s = MemoryStack.stackPush()) {
            vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 12, s.ints(2));
        }
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, select);
        vkCmdDispatch(cmd, Math.ceilDiv(size.width(), 8), Math.ceilDiv(size.height(), 8), 1);
        Kernels.queueReady(cmd);
        indirect(cmd, shade, work.handle, 48);
        Kernels.next(cmd);
        return indirectProgram;
    }

    @Override public void close() {
        if (work != null) work.close();
        for (long program : new long[]{primary, sheltered, mirror, link, select, shade, gather, indirectProgram})
            if (program != 0) vkDestroyPipeline(gpu.d, program, null);
    }
}
