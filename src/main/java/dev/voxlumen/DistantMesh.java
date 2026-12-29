package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;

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
    private final DistantFaces.Selection selection = new DistantFaces.Selection();
    private DistantFaces source;
    private Gpu.Buffer vertices, detail;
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
        return columns * rows + faces;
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

    // A nearly full TLAS still gets all faces via the original two-group BLAS.
    static boolean split(int faces, int instances) {
        if (instances >= Frame.MAX_INSTANCES) throw new IllegalStateException("No room for distant geometry");
        return faces > 0 && instances < Frame.MAX_INSTANCES - 1;
    }

    // The Build descriptors live only until the enclosing MemoryStack pops.
    record Builds(Accel.Build dynamic, Accel.Structure patches, long address,
                  Accel.Build exact, Accel.Structure blocks, Transform key) {}

    Builds attach(Frame frame, MemoryStack stack) {
        int count = columns * rows + faces;
        boolean split = split(faces, frame.count());
        var data = frame.sceneUpload.mapped;
        Transform key = split ? new Transform(data) : null;
        boolean reuse = split && cached != null && key.equals(transform);
        if (faces != 0) {
            // This mapped buffer belongs to the current in-flight slot.
            if (detail == null || detail.bytes < selection.bytes()) {
                if (detail != null) detail.close();
                int capacity = Math.ceilDiv(selection.bytes(), 65536) * 65536;
                detail = frame.gpu.upload(capacity, Gpu.STORAGE);
                selection.reset();
            }
            if (selection.upload(detail.mapped.asIntBuffer())) reuse = false;
        }
        int bytes = Math.ceilDiv(count, 8192) * 8192 * Geometry.QUAD;
        if (vertices == null || vertices.bytes < bytes) {
            reuse = false;
            if (vertices != null) vertices.close();
            vertices = frame.gpu.buffer(bytes, Gpu.INPUT | Gpu.STORAGE);
        }
        Accel.Build exact = null;
        Accel.Structure blocks = null;
        if (!reuse) cached = null;
        if (split) {
            if (reuse) blocks = cached;
            else {
                exact = accel.new Build(stack, false, faces, faces, true);
                blocks = solids.fit(exact);
            }
            frame.add(blocks, vertices.address, Integer.MIN_VALUE | faces, MASK, 0, 0, 0, 0);
        }
        // Use local primitive indices for the non-opaque patches. Both the
        // triangle input and the hit shader start at this same vertex base.
        int first = split ? faces : 0;
        int opaque = faces - first;
        long address = vertices.address + (long) first * Geometry.QUAD;
        var dynamic = accel.new Build(stack, false, count - first, opaque, true);
        var patches = slot.fit(dynamic);
        frame.add(patches, address, Integer.MIN_VALUE | opaque, MASK, 0, 0, 0, 0);
        data.putInt(Frame.EFFECTS, data.getInt(Frame.EFFECTS) | DistantTerrain.RAY_MESH);
        return new Builds(dynamic, patches, address, exact, blocks, key);
    }

    void record(VkCommandBuffer cmd, Frame frame, Kernels kernels, long[] views, Builds builds) {
        boolean reuse = builds.blocks != null && builds.exact == null;
        kernels.distantMesh(cmd, frame, views, vertices, columns, rows, faces == 0 ? frame.scene : detail,
                faces, selection.levels(), reuse);
        // The BLAS reads positions and the subsequent ray queries read material attributes.
        Gpu.barrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK_ACCESS_SHADER_READ_BIT);
        if (builds.exact != null) builds.exact.record(cmd, builds.blocks, vertices.address);
        builds.dynamic.record(cmd, builds.patches, builds.address);
        // The encoder returns this Frame to the pool only after execution.
        // Never publish a fitted slot as built from attach().
        cached = builds.blocks;
        transform = builds.key;
    }

    @Override public void close() {
        source = null;
        cached = null;
        transform = null;
        selection.clear();
        if (detail != null) {
            detail.close();
            detail = null;
        }
        slot.close();
        solids.close();
        if (vertices != null) {
            vertices.close();
            vertices = null;
        }
    }
}
