package dev.voxlumen;

import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import static org.lwjgl.vulkan.VK12.*;
import static org.lwjgl.vulkan.KHRAccelerationStructure.*;

/**
 * A broad phase for many shadow rays aimed at the same local lights. It has
 * its own acceleration structure so it cannot affect the order of real hits.
 * Each instance belongs to a retired frame slot, just like the dynamic BLAS.
 */
final class LightVisibility implements AutoCloseable {
    static final int STRIDE = 32;
    private static final int LIMIT = 131072, GROUPS = LIMIT / 64 + 384;
    private final Accel.Reusable bottom, top;
    private Gpu.Buffer groups, instance, boxes;
    private int count, idle;
    long root;

    LightVisibility(Accel accel) {
        bottom = accel.new Reusable();
        top = accel.new Reusable();
    }

    // Bound the actual uploaded geometry, not the nominal section. Resource
    // packs can move faces outside their block and even outside the section.
    static float radius(ByteBuffer data, int first, int quads) {
        float r = 0;
        for (int i = first, end = first + Geometry.QUAD * quads; i < end; i += Geometry.STRIDE) {
            float x = Math.abs(data.getFloat(i)-8), y = Math.abs(data.getFloat(i+4)-8), z = Math.abs(data.getFloat(i+8)-8);
            r = Math.max(r, Math.max(x, Math.max(y, z)));
        }
        return r;
    }

    static boolean nearby(float x, float y, float z, float radius) {
        // Receivers in the 32-block cube, a 15-block light radius and room
        // for both the disk samples and the width of the receiver patch.
        float d = Math.max(Math.abs(x+8), Math.max(Math.abs(y+8), Math.abs(z+8)));
        return d <= 32 + radius;
    }

    void begin(Gpu gpu) {
        idle = count = 0;
        if (groups == null) groups = gpu.upload(GROUPS * STRIDE, Gpu.STORAGE);
        groups.mapped.clear();
    }

    void skip() {
        if (groups != null && ++idle >= 64) close();
    }

    // One descriptor per workgroup. The output is densely packed, including
    // sections with fewer than 64 faces. A partial index cannot prove a miss.
    boolean add(long address, int id, int faces, int opaque, float x, float y, float z) {
        ByteBuffer out = groups.mapped;
        if (faces > LIMIT-count || Math.ceilDiv(faces,64)*STRIDE > out.remaining()) return false;
        for (int first = 0; first < faces; first += 64) {
            int n = Math.min(64, faces-first);
            out.putLong(address + (long)first*Geometry.QUAD).putInt(count).putInt((id<<8)|n);
            out.putFloat(x).putFloat(y).putFloat(z).putInt(Math.max(0, opaque-first));
            count += n;
        }
        return true;
    }

    void build(VkCommandBuffer cmd, Gpu gpu, Accel accel, long layout, long shader) {
        if (count == 0) return;
        if (boxes == null || boxes.bytes < count*STRIDE) {
            int capacity = Math.min(LIMIT, count + Math.max(4096,count/4));
            var larger = gpu.buffer(capacity*STRIDE, Gpu.STORAGE | Gpu.INPUT);
            if (boxes != null) boxes.close();
            boxes = larger;
        }
        try (var s = MemoryStack.stackPush()) {
            var build = accel.new Build(s,count,STRIDE);
            var blas = bottom.fit(build);
            var world = accel.new Build(s,true,1,0,true);
            var tlas = top.fit(world);
            if (instance == null) instance = gpu.upload(64,Gpu.INPUT);
            Accel.writeInstance(instance.mapped.clear(),0,1,blas.address,0,0,0);
            vkCmdBindPipeline(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,shader);
            vkCmdPushConstants(cmd,layout,VK_SHADER_STAGE_COMPUTE_BIT,0,s.longs(groups.address,boxes.address));
            vkCmdDispatch(cmd,groups.mapped.position()/STRIDE,1,1);
            // The AS builder reads the first six floats. The visibility
            // query also reads each box's exact plane and owner directly.
            Gpu.barrier(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR|VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
            build.record(cmd,blas,boxes.address);
            Accel.bottomReady(cmd);
            world.record(cmd,tlas,instance.address);
            root = tlas.address;
        }
    }

    long address() { return boxes.address; }

    @Override public void close() {
        top.close();
        bottom.close();
        if (instance != null) instance.close();
        if (boxes != null) boxes.close();
        if (groups != null) groups.close();
        instance = boxes = groups = null;
        root = 0;
    }
}
