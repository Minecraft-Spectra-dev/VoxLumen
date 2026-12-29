package dev.voxlumen;

import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;

import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.VK12.*;

/** One camera-relative opaque layer for secondary rays. The camera samples the original material buffers. */
final class DistantMesh implements AutoCloseable {
    // Separate from world, hand, water and self masks. Keep ordinary primary intersections authoritative.
    static final int MASK = 32;
    private static final int MAX_QUADS = 65536;
    private final Accel.Reusable slot;
    private final DistantFaces.Selection selection = new DistantFaces.Selection();
    private DistantFaces source;
    private Gpu.Buffer vertices, detail;
    private int faces;
    private int columns, rows, sourceWidth, sourceHeight;

    DistantMesh(Accel accel) {
        slot = accel.new Reusable();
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

    Accel.Structure attach(Frame frame, Accel.Build build) {
        int count = columns * rows + faces;
        if (faces != 0) {
            // This mapped buffer belongs to the current in-flight slot.
            if (detail == null || detail.bytes < selection.bytes()) {
                if (detail != null) detail.close();
                int capacity = Math.ceilDiv(selection.bytes(), 65536) * 65536;
                detail = frame.gpu.upload(capacity, Gpu.STORAGE);
                selection.reset();
            }
            selection.upload(detail.mapped.asIntBuffer());
        }
        int bytes = Math.ceilDiv(count, 8192) * 8192 * Geometry.QUAD;
        if (vertices == null || vertices.bytes < bytes) {
            if (vertices != null) vertices.close();
            vertices = frame.gpu.buffer(bytes, Gpu.INPUT | Gpu.STORAGE);
        }
        var blas = slot.fit(build);
        // Mark this single opaque group so secondary rays can decode its material directly.
        frame.add(blas, vertices.address, count | Integer.MIN_VALUE, MASK, 0, 0, 0, 0);
        var data = frame.sceneUpload.mapped;
        data.putInt(Frame.EFFECTS, data.getInt(Frame.EFFECTS) | DistantTerrain.RAY_MESH);
        return blas;
    }

    void record(VkCommandBuffer cmd, Frame frame, Kernels kernels, long[] views, Accel.Build build, Accel.Structure blas) {
        kernels.distantMesh(cmd, frame, views, vertices, columns, rows, faces == 0 ? frame.scene : detail, faces, selection.levels());
        // The BLAS reads positions and the subsequent ray queries read material attributes.
        Gpu.barrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK_ACCESS_SHADER_READ_BIT);
        build.record(cmd, blas, vertices.address);
    }

    @Override public void close() {
        source = null;
        selection.clear();
        if (detail != null) {
            detail.close();
            detail = null;
        }
        slot.close();
        if (vertices != null) {
            vertices.close();
            vertices = null;
        }
    }
}
