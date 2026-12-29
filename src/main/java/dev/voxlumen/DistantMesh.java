package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;

import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.VK12.*;

/** One camera-relative opaque layer for secondary rays. The camera samples the original material buffers. */
final class DistantMesh implements AutoCloseable {
    // Separate from world, hand, water and self masks. Keep ordinary primary intersections authoritative.
    static final int MASK = 32;
    private static final int MAX_QUADS = 65536;
    private final Accel accel;
    private final Accel.Reusable slot, solids;
    private Accel.Structure cached;
    private Transform transform;
    private Projection projection;
    private Accel.Structure updateSource;
    private final DistantFaces.Selection selection = new DistantFaces.Selection();
    private DistantFaces source;
    private Gpu.Buffer vertices, detail;
    private IntBuffer detailWords;
    private int faces;
    private int columns, rows, sourceWidth, sourceHeight;

    DistantMesh(Accel accel) {
        this.accel = accel;
        slot = accel.new Reusable();
        solids = accel.new Reusable();
    }

    void faces(DistantFaces faces) { source = faces; }

    void sourceExtent(DistantTerrain.Layer layer) {
        source = null;
        var depth = layer.hasOpaque() ? layer.opaqueDepth() : layer.depth();
        sourceWidth = depth.getWidth(0);
        sourceHeight = depth.getHeight(0);
    }

    // lod_mesh rejects centres inside the near sphere. A corner's depth
    // can differ by span*z and its ray by at most the half-cell diagonal.
    // Projecting that displacement onto a face only shortens it. Thus every
    // point of either triangle stays outside this smaller, concentric sphere.
    static float innerRadius(int w, int h, int columns, int rows, float tanX, float tanY, float near) {
        if (w <= 0 || h <= 0 || tanX <= 0 || tanY <= 0) return 0;
        double dx = 2.0 * tanX * Math.ceilDiv(w, 2 * columns) / w;
        double dy = 2.0 * tanY * Math.ceilDiv(h, 2 * rows) / h;
        double span = Math.min(.25, 24.0 * Math.min(tanX / columns, tanY / rows));
        return (float) (near * Math.max(0, .999 - span - (1 + span) * Math.hypot(dx, dy)));
    }

    // Indices and vertices cover any selection at this resolution. A turn can
    // replace every tile, but must not free and resize either in-flight slot.
    private int capacity() {
        return columns * rows + (source == null ? 0 : DistantFaces.MAX_FACES);
    }

    int plan(ByteBuffer scene) {
        int mode = scene.getInt(Frame.DISTANT + 12);
        if ((scene.getInt(Frame.EFFECTS) & DistantTerrain.ENABLED) == 0 ||
                (mode != DistantTerrain.DH_MATERIALS && mode != DistantTerrain.SG_MATERIALS)) {
            if (vertices != null) close();
            return 0;
        }
        // The provider renders at the output extent. Scaling its ray mesh by the
        // already reduced input would lower reflection detail a second time.
        // Keep the same upper bound even at 4K or world-border view distance.
        int width = scene.getInt(Frame.DIMENSIONS + 8), height = scene.getInt(Frame.DIMENSIONS + 12);
        double scale = Math.min(.25, Math.sqrt((double) MAX_QUADS / width / height));
        columns = Math.clamp((int) (width * scale), 1, MAX_QUADS);
        rows = Math.clamp((int) (height * scale), 1, MAX_QUADS / columns);
        float inner = innerRadius(sourceWidth, sourceHeight, columns, rows,
                scene.getFloat(12), scene.getFloat(28), scene.getFloat(44));
        scene.putFloat(Frame.LOD_SHIFT + 8, 1f / rows).putFloat(Frame.LOD_SHIFT + 12, inner * inner);
        faces = selection.plan(source, scene, rows);
        return capacity();
    }

    // Together with the selected immutable Tile[] these are all inputs to
    // blockFace and curveVertex. Compare raw bits even for sub-block motion.
    record Transform(long origin, long offset, int eyeY, int sea, long radius, long anchor) {
        Transform(ByteBuffer data) {
            this(data.getLong(Frame.WEATHER_OFFSET + 16), data.getLong(Frame.WEATHER_OFFSET + 24),
                    data.getInt(Frame.VIEW_BYTES - 56), data.getInt(Frame.DISTANT + 8),
                    data.getLong(Frame.CURVE), data.getLong(Frame.CURVE + 8));
        }
    }

    // Jitter changes the sampled triangles on every frame. Even with a fixed
    // projection and block set we must refit, never reuse old patch geometry.
    record Projection(long right, long tanX, long up, long tanY, long forward, long near, long depth,
                      int width, int height, int columns, int rows) {
        Projection(ByteBuffer data, int width, int height, int columns, int rows) {
            this(data.getLong(0), data.getLong(8), data.getLong(16), data.getLong(24), data.getLong(32),
                    data.getLong(40), data.getLong(Frame.DISTANT), width, height, columns, rows);
        }
    }

    // A nearly full TLAS still gets all faces via the original two-group BLAS.
    static boolean split(int faces, int instances) {
        if (instances >= Frame.MAX_INSTANCES) throw new IllegalStateException("No room for distant geometry");
        return faces > 0 && instances < Frame.MAX_INSTANCES - 1;
    }

    // The Build descriptors live only until the enclosing MemoryStack pops.
    record Builds(Accel.Build dynamic, Accel.Structure patches, long address,
                  Accel.Build exact, Accel.Structure blocks, Transform key,
                  Projection view, boolean updatable, boolean refit, boolean refitBlocks) {}

    Builds attach(Frame frame, MemoryStack stack) {
        int count = columns * rows + faces;
        boolean split = split(faces, frame.count());
        var data = frame.sceneUpload.mapped;
        Transform key = new Transform(data);
        boolean sameOrigin = key.equals(transform);
        boolean sameBlocks = split && cached != null;
        if (faces != 0) {
            // The selection already enforces this limit including the header.
            // Allocate only on first use, not at every 64 KiB crossing.
            if (detail == null) {
                detail = frame.gpu.upload(DistantFaces.MAX_WORDS * Integer.BYTES, Gpu.STORAGE);
                detailWords = detail.mapped.asIntBuffer();
                selection.reset();
            }
            if (selection.upload(detailWords)) sameBlocks = false;
        }
        int bytes = Math.ceilDiv(capacity(), 8192) * 8192 * Geometry.QUAD;
        if (vertices == null || vertices.bytes < bytes) {
            sameBlocks = false;
            if (vertices != null) vertices.close();
            vertices = frame.gpu.buffer(bytes, Gpu.INPUT | Gpu.STORAGE);
        }
        Accel.Build exact = null;
        Accel.Structure blocks = null;
        // Projection-only providers (including DH) have no block BLAS to reuse.
        boolean stable = sameBlocks || (faces == 0 && cached == null && sameOrigin);
        boolean refitBlocks = false;
        if (split) {
            if (sameBlocks && sameOrigin) blocks = cached;
            else {
                // Translating the camera changes even curved world vertices,
                // but an unchanged selection still has the same triangle indices.
                exact = accel.new Build(stack, false, faces, faces, true, 0, true);
                blocks = solids.fit(exact);
                refitBlocks = sameBlocks && blocks == cached;
            }
            frame.add(blocks, vertices.address, Integer.MIN_VALUE | faces, MASK, 0, 0, 0, 0);
        }
        // Use local primitive indices for the non-opaque patches. Both the
        // triangle input and the hit shader start at this same vertex base.
        int first = split ? faces : 0;
        int opaque = faces - first;
        long address = vertices.address + (long) first * Geometry.QUAD;
        Projection view = opaque == 0 ? new Projection(data, sourceWidth, sourceHeight, columns, rows) : null;
        // Rebuild when turning or zooming. Refitting widely separated
        // patches would make subsequent traversal more expensive.
        boolean updatable = stable && view != null && view.equals(projection);
        var dynamic = accel.new Build(stack, false, count - first, opaque, true, 0, updatable);
        var patches = slot.fit(dynamic);
        boolean refit = updatable && patches == updateSource;
        updateSource = cached = null;
        frame.add(patches, address, Integer.MIN_VALUE | opaque, MASK, 0, 0, 0, 0);
        data.putInt(Frame.EFFECTS, data.getInt(Frame.EFFECTS) | DistantTerrain.RAY_MESH);
        return new Builds(dynamic, patches, address, exact, blocks, key, view, updatable, refit, refitBlocks);
    }

    void record(VkCommandBuffer cmd, Frame frame, Kernels kernels, long[] views, Builds builds) {
        boolean reuse = builds.blocks != null && builds.exact == null;
        int levels = selection.levels() | (builds.updatable ? Integer.MIN_VALUE : 0);
        kernels.distantMesh(cmd, frame, views, vertices, columns, rows, faces == 0 ? frame.scene : detail,
                faces, levels, reuse);
        // The BLAS reads positions and the subsequent ray queries read material attributes.
        int build = VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR;
        boolean update = builds.refit || builds.refitBlocks;
        int previous = update ? VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR : 0;
        Gpu.barrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | (update ? build : 0),
                VK_ACCESS_SHADER_WRITE_BIT | previous, build | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK_ACCESS_SHADER_READ_BIT | previous);
        if (builds.exact != null) builds.exact.record(cmd, builds.blocks, vertices.address, builds.refitBlocks);
        builds.dynamic.record(cmd, builds.patches, builds.address, builds.refit);
        projection = builds.view;
        if (builds.updatable) updateSource = builds.patches;
        // The encoder returns this Frame to the pool only after execution.
        // Never publish a fitted slot as built from attach().
        cached = builds.blocks;
        transform = builds.key;
    }

    @Override public void close() {
        source = null;
        cached = null;
        transform = null;
        projection = null;
        updateSource = null;
        selection.clear();
        if (detail != null) {
            detail.close();
            detail = null;
            detailWords = null;
        }
        slot.close();
        solids.close();
        if (vertices != null) {
            vertices.close();
            vertices = null;
        }
    }
}
