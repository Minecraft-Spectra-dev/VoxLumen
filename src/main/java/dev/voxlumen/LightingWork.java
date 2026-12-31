package dev.voxlumen;

import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import static org.lwjgl.vulkan.VK12.*;

/** Bounded device-local scratch. The individual passes always have an inline path. */
final class LightingWork implements AutoCloseable {
    private static final int MAX_BYTES = 64 << 20, MAX_LAYERED_BYTES = 96 << 20;
    private static final int HEADER = 16, CELL_HEADER = 32, SITE_BYTES = 64;
    // The 32-byte header, 2^18 hash slots, 8192 reflection bins and
    // at most 65535 records of 48 bytes leave 16 bytes unused.
    private static final int BIN_BYTES = 8192 * Integer.BYTES;
    private static final int TABLE_BYTES = (4 << 18) + BIN_BYTES;
    private static final int REGION = (4 << 20) + BIN_BYTES;
    private static final int CELL_BYTES = REGION + LightVisibility.REGION_BYTES;
    // Three vec4s per ray for the header and two 128-bit visibility masks.
    private static final int PLANES = 3, MAX_PAIRS = 64;
    private final Gpu gpu;
    private final long layout, reflectionLight, volumeSites, volumeLight;
    final LayeredReflections layers;
    long shadowBounds;
    private long shadowMark, shadowVisibility, shadowIndirect, shadowReflection, shoreDense, reflectionOrder, scatterCells;
    private int cellOffset;
    private Gpu.Buffer scratch;
    private int idle;
    private boolean failed, visibilityFailed, limited;
    boolean enabled = true;

    LightingWork(Gpu gpu, long layout) {
        this.gpu = gpu;
        this.layout = layout;
        reflectionLight = gpu.pipeline(layout, "reflection_light");
        volumeSites = gpu.pipeline(layout, "volume_sites");
        volumeLight = gpu.pipeline(layout, "volume_light");
        layers = new LayeredReflections(gpu, layout);
        try {
            scatterCells = gpu.pipeline(layout, "scatter_cells");
        } catch (RuntimeException ex) {
            Config.LOG.warn("Volume light index unavailable, scanning the original emitter lists", ex);
        }
        try {
            shadowBounds = gpu.pipeline(layout, "shadow_bounds");
            shadowMark = gpu.pipeline(layout, "shadow_mark");
            shadowVisibility = gpu.pipeline(layout, "shadow_visibility");
            shadowIndirect = gpu.pipeline(layout, "indirect_cells");
            shadowReflection = gpu.pipeline(layout, "reflection_cells");
            shoreDense = gpu.pipeline(layout, "shore_dense");
            reflectionOrder = gpu.pipeline(layout, "reflection_order");
        } catch (RuntimeException ex) {
            disableVisibility(ex);
        }
    }

    void disableVisibility(RuntimeException ex) {
        visibilityFailed = true;
        Config.LOG.warn("Local shadow acceleration unavailable, tracing individual shadows", ex);
    }

    boolean useVisibility(Frame frame, View camera) {
        ByteBuffer view = frame.sceneUpload.mapped;
        int flags = view.getInt(Frame.FLAGS_OFFSET);
        if (!enabled || failed || visibilityFailed || (view.getInt(Frame.EFFECTS) & DistantTerrain.ENABLED) != 0
                || view.getInt(Frame.LIGHT_GRID) == 0 || (flags & 255) != 2 || !Kernels.diffuseRr(view,flags)
                || !dense(view)) return false;
        // A roof with many emitters can cost more diffuse shadow rays than
        // the reflection pass, even when looking away from the water.
        frame.visibility.broad = frame.water != null && broadWater(frame.water.map,camera);
        return wantCells(view, frame.visibility.broad);
    }

    static boolean wantCells(ByteBuffer view, boolean broad) {
        return (broad || view.getFloat(SkyOcclusion.INDEX) > 0) && LightGrid.eyeCount(view) >= 64;
    }

    static boolean dense(ByteBuffer view) {
        // The fixed list contains the nearest lights even when the full index
        // spans thousands of sources deep underground or behind the camera.
        int count = (int) view.getFloat(Frame.VIEW_BYTES - 4);
        if (count < 24) return false;
        int nearby = 0;
        for (int i = 0; i < count; i++) {
            int offset = Frame.VIEW_BYTES + 32 * i;
            float x = view.getFloat(offset), y = view.getFloat(offset + 4), z = view.getFloat(offset + 8);
            if (x*x + y*y + z*z < 20*20 && ++nearby >= 24) return true;
        }
        return false;
    }

    // Estimate how much of the view the nearby sheets occupy. Side faces and
    // waves can tilt, so use a unit patch facing the ray. This only selects
    // the scheduling path. Both paths trace the real mesh at full resolution.
    static boolean broadWater(WaterMap map, View camera) {
        if (map == null || map.layers == 0) return false;
        float x0 = (float)(map.x - camera.eye().x) + .5f;
        float z0 = (float)(map.z - camera.eye().z) + .5f;
        float eyeY = (float)camera.eye().y;
        // About one eighth of the projected view pays for the extra dispatches.
        float remaining = .5f * camera.tanX() * camera.tanY();
        for (int layer = 0; layer < map.layers; layer++) {
            for (int i = 0; i < WaterMap.AREA; i++) {
                float top = map.height(i, layer);
                if (top == WaterContacts.DRY) continue;
                float x = x0 + i % WaterMap.SIDE, y = top - eyeY, z = z0 + i / WaterMap.SIDE;
                float depth = camera.forward().dot(x,y,z);
                if (depth <= 0 || Math.abs(camera.right().dot(x,y,z)) > depth * camera.tanX() ||
                        Math.abs(camera.up().dot(x,y,z)) > depth * camera.tanY()) continue;
                remaining -= 1f / (.25f + x*x + y*y + z*z);
                if (remaining <= 0) return true;
            }
        }
        return false;
    }

    static int reflectionBytes(RenderSize size, boolean cells, boolean layered) {
        // More than one specular hit per pixel is common looking through
        // flowing water. Overflow always uses the original inline lighting.
        long sites = (long)size.width()*size.height();
        if (cells && layered) sites += sites / 2;
        return (int)Math.min(cells && layered ? MAX_LAYERED_BYTES : MAX_BYTES,
                HEADER + (cells ? CELL_BYTES : 0) + sites*SITE_BYTES);
    }

    // Keep space for dynamic receivers but avoid reserving a full image
    // of reflections just for the diffuse visibility table. Overflowing
    // receivers still evaluate the same light sequence inline.
    static int indoorBytes(RenderSize size) {
        long sites = Math.ceilDiv((long) size.width() * size.height(), 4);
        return (int) Math.min(16 << 20, HEADER + CELL_BYTES + sites * SITE_BYTES);
    }

    // A second interface discards the single-bed result. Under a roof with
    // many local lights this also repeats expensive shadow work. Send those
    // pixels straight to trace, which can queue every reflected receiver.
    static int primaryFlags(ByteBuffer view, int flags, boolean broad) {
        if (broad && (flags & NativeTiles.SHORE) != 0 && view.getLong(Frame.SHADOWS+8) != 0 && view.getInt(Frame.WATER_OFFSET+4) > 1 &&
                view.getFloat(SkyOcclusion.INDEX) > 0 && view.getFloat(Frame.LENS+12) >= 2)
            return flags & ~(NativeTiles.AIR_PRIMARY | NativeTiles.SHORE);
        return flags;
    }

    private void reserve(int bytes) {
        if (bytes == 0) {
            if (scratch != null && ++idle >= 64) retire();
            return;
        }
        idle = 0;
        if (failed || scratch != null && scratch.bytes >= bytes) return;
        try {
            var buffer = gpu.buffer(bytes, Gpu.STORAGE | Gpu.COPY | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT);
            retire();
            scratch = buffer;
        } catch (RuntimeException ex) {
            if (bytes > MAX_BYTES) {
                limited = true;
                Config.LOG.warn("Larger reflection queue unavailable, keeping the standard lighting budget", ex);
                reserve(MAX_BYTES);
                return;
            }
            failed = true;
            Config.LOG.warn("Lighting scratch unavailable, shading remaining samples inline", ex);
        }
    }

    private void retire() {
        if (scratch != null) gpu.later(scratch::close);
        scratch = null;
    }

    static int volumePairs(ByteBuffer view, boolean dense) {
        int columns = view.getInt(Volumetrics.GRID) * view.getInt(Volumetrics.GRID + 4);
        if (columns == 0 || view.getInt(Frame.LIGHT_GRID) == 0 || view.getFloat(Volumetrics.LIGHT + 4) <= 0 ||
                (view.getInt(Frame.FLAGS_OFFSET) & NativeTiles.REUSE) != 0) return 0;
        // With few nearby lights an upward view largely crosses empty cells.
        // Leave those columns on the single-dispatch path.
        if (!dense && view.getFloat(36) >= Math.abs(view.getFloat(4) * view.getFloat(12)) +
                Math.abs(view.getFloat(20) * view.getFloat(28))) return 0;
        return Math.clamp(MAX_BYTES / (16 * columns) - PLANES, 0, MAX_PAIRS);
    }

    // LightSet keeps the nearest emitters in the fixed array even when
    // the grid overflows it. scatteredLocal has a hard 15-block radius.
    // Leave a margin for float rounding in both distance calculations.
    static float unlitRadius(ByteBuffer view) {
        if (view.getFloat(Frame.VIEW_BYTES - 4) != Frame.LIGHTS) return 0;
        float nearest = Float.POSITIVE_INFINITY;
        for (int i = 0; i < Frame.LIGHTS; i++) {
            int offset = Frame.VIEW_BYTES + 32 * i;
            float x = view.getFloat(offset), y = view.getFloat(offset + 4), z = view.getFloat(offset + 8);
            nearest = Math.min(nearest, x*x + y*y + z*z);
            if (nearest <= 225) return 0;
        }
        return Float.isFinite(nearest) ? Math.max(0, (float)Math.sqrt(nearest) - 15.05f) : 0;
    }

    int prepare(VkCommandBuffer cmd, Frame frame, View camera) {
        ByteBuffer view = frame.sceneUpload.mapped;
        RenderSize size = camera.size();
        boolean dense = enabled && dense(view);
        boolean cells = dense && frame.visibility.root != 0 && frame.replaySource == null;
        boolean queue = cells || dense && frame.water != null && broadWater(frame.water.map, camera);
        int bytes = cells && !frame.visibility.broad ? indoorBytes(size) :
                queue ? reflectionBytes(size, cells, !limited && view.getFloat(Frame.LENS+12) >= 2) : 0;
        int pairs = enabled ? volumePairs(view, dense) : 0;
        float unlit = pairs > 0 ? unlitRadius(view) : 0;
        if (unlit > view.getFloat(Volumetrics.AIR + 4)) pairs = 0;
        int width = view.getInt(Volumetrics.GRID), height = view.getInt(Volumetrics.GRID + 4);
        int planeBytes = 16 * width * height;
        // The volume integrator finishes before trace starts writing the
        // reflection queue, so both workloads can use the same allocation.
        reserve(Math.max(bytes, pairs == 0 ? 0 : (pairs + PLANES) * planeBytes));
        cellOffset = cells && scratch != null && scratch.bytes >= Math.min(bytes, MAX_BYTES) ? scratch.bytes - CELL_BYTES : 0;
        // The header is still host-owned until the command buffer is submitted.
        if (cellOffset != 0) view.putLong(Frame.SHADOWS+8, scratch.address+cellOffset);
        if (width > 0) {
            if (scratch == null || scratch.bytes < (pairs + PLANES) * planeBytes) pairs = 0;
            boolean indexed = dense && view.getInt(Frame.LIGHT_GRID) != 0 && view.getFloat(Volumetrics.LIGHT+4)>0;
            if (scatterCells != 0 && frame.replaySource == null &&
                    (indexed || pairs > 0 && (view.getInt(Frame.FLAGS_OFFSET) & View.RR_MODE_BIT) != 0) &&
                    (view.getInt(Frame.EFFECTS) & Frame.PROGRESSIVE) == 0) {
                int start = LightGrid.reserveScatter(view, frame.scene.bytes);
                if (start != 0) try (var s = MemoryStack.stackPush()) {
                    vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, s.longs(frame.scene.address+start));
                    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, scatterCells);
                    int side = LightGrid.SCATTER_SIDE;
                    vkCmdDispatch(cmd, side, side, side);
                    Kernels.next(cmd);
                }
            }
            try (var s = MemoryStack.stackPush()) {
                long address = pairs == 0 ? 0 : scratch.address;
                vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0,
                        s.ints((int) address, (int) (address >>> 32), pairs, Float.floatToRawIntBits(unlit)));
            }
            if (pairs > 0) {
                int x = Math.ceilDiv(width, 8), y = Math.ceilDiv(height, 8);
                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, volumeSites);
                vkCmdDispatch(cmd, x, y, 1);
                Kernels.next(cmd);
                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, volumeLight);
                vkCmdDispatch(cmd, x, y, pairs);
                Kernels.next(cmd);
            }
        }
        return !queue || scratch == null ? 0 : ((cellOffset == 0 ? scratch.bytes : cellOffset) - HEADER) / SITE_BYTES;
    }

    long shoreProgram(long ordinary) {
        return cellOffset != 0 ? shoreDense : ordinary;
    }

    void beginReflections(VkCommandBuffer cmd, int capacity, LightVisibility visibility) {
        try (var s = MemoryStack.stackPush()) {
            long address = 0;
            if (capacity != 0) {
                address = scratch.address;
                Gpu.barrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                        VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
                        VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
                // One X group per 1024 receivers (16 groups of 64 threads).
                vkCmdUpdateBuffer(cmd, scratch.handle, 0, s.ints(0, 16, 1, 0));
                if (cellOffset != 0) {
                    layers.initializeCells(cmd, s, scratch.handle, cellOffset, visibility);
                    vkCmdUpdateBuffer(cmd, scratch.handle, cellOffset + REGION, visibility.region(s));
                    vkCmdFillBuffer(cmd, scratch.handle, cellOffset+CELL_HEADER, TABLE_BYTES, 0);
                }
                Gpu.barrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                        VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
            }
            // Always set the limit. The previous dispatch may have used the
            // same push constants for another indirect queue.
            vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0,
                    s.ints((int) address, (int) (address >>> 32), capacity, 0));
        }
    }

    private void orderReflections(VkCommandBuffer cmd) {
        // Histogram, exclusive prefix sum, then an index permutation. The
        // receivers and their per-pixel accumulation chains never move.
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, reflectionOrder);
        try (var s = MemoryStack.stackPush()) {
            for (int phase = 0; phase < 3; phase++) {
                vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 12, s.ints(phase));
                if (phase == 1) vkCmdDispatch(cmd, 1, 1, 1);
                else vkCmdDispatchIndirect(cmd, scratch.handle, 0);
                Kernels.next(cmd);
            }
            vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 12, s.ints(0));
        }
    }

    long finishReflections(VkCommandBuffer cmd, LightVisibility visibility, RenderSize size, int capacity, long indirect) {
        if (cellOffset != 0) {
            // The sparse pass only chooses where to cache proofs. Every pixel
            // still evaluates its own light samples, including cache misses.
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, shadowMark);
            vkCmdDispatch(cmd, Math.ceilDiv(size.width(),32), Math.ceilDiv(size.height(),32), 1);
            Kernels.queueReady(cmd);
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, shadowVisibility);
            try (var s = MemoryStack.stackPush()) {
                vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, s.longs(scratch.address + cellOffset + REGION, visibility.root));
                vkCmdDispatchIndirect(cmd, scratch.handle, cellOffset);
                long ptr = scratch.address;
                vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, s.ints((int)ptr,(int)(ptr>>>32),capacity,0));
            }
            Kernels.next(cmd);
            if (!layers.active()) orderReflections(cmd);
            indirect = shadowIndirect;
        }
        long program = cellOffset != 0 ? layers.lighting(cmd, scratch.handle, shadowReflection) : reflectionLight;
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, program);
        vkCmdDispatchIndirect(cmd, scratch.handle, 0);
        Kernels.next(cmd);
        try (var s = MemoryStack.stackPush()) {
            vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 12, s.ints(1));
        }
        vkCmdDispatchIndirect(cmd, scratch.handle, 0);
        Kernels.next(cmd);
        return layers.diffuse(cmd, size, indirect);
    }

    @Override public void close() {
        layers.close();
        if (scratch != null) scratch.close();
        if (scatterCells != 0) vkDestroyPipeline(gpu.d, scatterCells, null);
        if (reflectionOrder != 0) vkDestroyPipeline(gpu.d, reflectionOrder, null);
        if (shoreDense != 0) vkDestroyPipeline(gpu.d, shoreDense, null);
        if (shadowReflection != 0) vkDestroyPipeline(gpu.d, shadowReflection, null);
        if (shadowIndirect != 0) vkDestroyPipeline(gpu.d, shadowIndirect, null);
        if (shadowVisibility != 0) vkDestroyPipeline(gpu.d, shadowVisibility, null);
        if (shadowMark != 0) vkDestroyPipeline(gpu.d, shadowMark, null);
        if (shadowBounds != 0) vkDestroyPipeline(gpu.d, shadowBounds, null);
        vkDestroyPipeline(gpu.d, volumeLight, null);
        vkDestroyPipeline(gpu.d, volumeSites, null);
        vkDestroyPipeline(gpu.d, reflectionLight, null);
    }
}
