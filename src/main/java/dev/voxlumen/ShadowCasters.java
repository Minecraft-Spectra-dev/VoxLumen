package dev.voxlumen;

import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import static dev.voxlumen.Geometry.*;

/** A second index over the same vertices for beamFilter and solidDistance.
 * Primary, reflection and transmission rays always see the complete mesh. */
final class ShadowCasters implements AutoCloseable {
    private final Arena pages;
    private final Accel accel;
    private boolean failed;

    ShadowCasters(Gpu gpu, Accel accel) {
        this.accel = accel;
        // Optional BLASes must never evict terrain from the main arena.
        pages = new Arena(gpu, 32);
    }

    // Match shadowDye and acceptShadow in hit.glsl. Keep both stained
    // glass and light-blocking tinted glass, even on geometry-only probes.
    private static boolean transparent(int material) {
        if ((material & DYNAMIC) != 0) return false;
        if ((material & GLASS) == 0)
            return (material & FIRE_VOLUME) != 0 && (material & (GRASS_BASE | GRASS_OVERLAY)) != (GRASS_BASE | GRASS_OVERLAY);
        int dye = material >>> GLASS_COLOR;
        return (material & (WATER | ICE | SEALED)) != 0 || dye == 0 || dye > 17;
    }

    // Only truncate a suffix. Both triangle IDs, the opaque group boundary
    // and all offsets (including paired grass masks) stay in the original mesh.
    static int prefix(ByteBuffer vertices, int start, int quads, int opaque) {
        while (quads > opaque) {
            int first = start + (quads - 1) * QUAD + 24;
            if (!transparent(vertices.getInt(first)) || !transparent(vertices.getInt(first + 2 * STRIDE))) break;
            quads--;
        }
        return quads;
    }

    // With no boat hull to clip, each ordinary liquid triangle is a
    // guaranteed optical hit. Check both windings and tolerate only the
    // per-corner skylight bits. Mixed foliage, glass and fire stay programmable.
    static boolean onlyWater(ByteBuffer vertices, int start, int quads, int opaque) {
        for (int i = opaque; i < quads; i++) {
            int p = start + i * QUAD + 24;
            if (!water(vertices.getInt(p)) || !water(vertices.getInt(p + 2 * STRIDE))) return false;
        }
        return opaque < quads;
    }

    private static boolean water(int flags) {
        return (flags & ~(255 << 12)) == (GLASS | WATER);
    }

    record Mesh(Accel.Structure blas, Arena.Slice slice, boolean waterOnly) {
        static final Mesh EMPTY = new Mesh(null, null, false);
        void free() {
            if (blas != null) {
                blas.close();
                slice.release();
            }
        }
    }
    record Upload(Mesh mesh, Accel.Build build) {}
    private static final Upload EMPTY = new Upload(Mesh.EMPTY, null);
    private static final Upload WATER_ONLY = new Upload(new Mesh(null, null, true), null);

    // null reuses the full BLAS, EMPTY omits this instance from shadow queries.
    Upload prepare(MemoryStack stack, ByteBuffer vertices, int start, int quads, int opaque) {
        if (failed) return null;
        int count = prefix(vertices, start, quads, opaque);
        if (count == quads) return null;
        boolean water = count == opaque && onlyWater(vertices, start, quads, opaque);
        if (count == 0) return water ? WATER_ONLY : EMPTY;
        Arena.Slice slice = null;
        try {
            var build = accel.new Build(stack, false, count, opaque, false);
            slice = pages.allocate(build.bytes);
            if (slice == null) return null;
            var blas = accel.new Structure(slice.buffer(), slice.offset(), build.bytes, false);
            return new Upload(new Mesh(blas, slice, water), build);
        } catch (IllegalStateException ex) {
            if (slice != null) slice.release();
            disable(ex);
            return null;
        }
    }

    void begin(Frame frame) {
        if (!failed) try {
            frame.beginCasters();
        } catch (IllegalStateException ex) {
            disable(ex);
        }
    }

    void build(VkCommandBuffer cmd, Frame frame) {
        if (!failed) try {
            frame.buildCasters(cmd, accel);
        } catch (IllegalStateException ex) {
            disable(ex);
        }
    }

    private void disable(IllegalStateException ex) {
        failed = true;
        Config.LOG.warn("Shadow acceleration unavailable, using the complete world", ex);
    }

    @Override public void close() { pages.close(); }
}
