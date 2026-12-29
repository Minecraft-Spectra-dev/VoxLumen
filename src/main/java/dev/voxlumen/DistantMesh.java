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
    private Gpu.Buffer vertices;
    private int columns, rows;

    DistantMesh(Accel accel) {
        slot = accel.new Reusable();
    }

    int plan(ByteBuffer scene, RenderSize size) {
        int mode = scene.getInt(Frame.DISTANT + 12);
        if ((scene.getInt(Frame.EFFECTS) & DistantTerrain.ENABLED) == 0 ||
                (mode != DistantTerrain.DH_MATERIALS && mode != DistantTerrain.SG_MATERIALS)) {
            if (vertices != null) close();
            return 0;
        }
        // Keep cells square in projection. Neither the number of LOD chunks nor
        // an unbounded render distance can grow the BLAS or its vertex buffer.
        double scale = Math.min(.25, Math.sqrt((double) MAX_QUADS / size.width() / size.height()));
        columns = Math.clamp((int) (size.width() * scale), 1, MAX_QUADS);
        rows = Math.clamp((int) (size.height() * scale), 1, MAX_QUADS / columns);
        return columns * rows;
    }

    Accel.Structure attach(Frame frame, Accel.Build build) {
        int count = columns * rows;
        int bytes = count * Geometry.QUAD;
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
        kernels.distantMesh(cmd, frame, views, vertices, columns, rows);
        // The BLAS reads positions and the subsequent ray queries read material attributes.
        Gpu.barrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK_ACCESS_SHADER_READ_BIT);
        build.record(cmd, blas, vertices.address);
    }

    @Override public void close() {
        slot.close();
        if (vertices != null) {
            vertices.close();
            vertices = null;
        }
    }
}
