package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import java.nio.ByteBuffer;
import static org.lwjgl.vulkan.VK12.*;
import static org.lwjgl.vulkan.KHRAccelerationStructure.*;

/** Hardware triangle BLAS per section, plus a camera-relative TLAS. All builds are device-side. */
final class Accel implements AutoCloseable {
    private static final int BUILD = VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR;
    private static final int AS_READ = VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR;
    private static final int AS_WRITE = VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR;
    private final Gpu gpu;
    private Gpu.Buffer index, scratch;
    private long scratchCursor;

    Accel(Gpu gpu) { this.gpu=gpu; }
    void begin() { scratchCursor=0; }
    void ensureIndices(VkCommandBuffer cmd,int quads) {
        int size = Math.multiplyExact(Math.max(1,quads),24);
        if (index!=null && index.bytes>=size) return;
        int count=Math.max(8192, Integer.highestOneBit(Math.max(1,quads-1))<<1);
        var upload=gpu.upload(count*24,Gpu.UPLOAD);
        gpu.later(upload::close);
        Geometry.indices(upload.mapped,count);
        if (index!=null) gpu.later(index::close);
        index=gpu.buffer(count*24,Gpu.INPUT|Gpu.COPY);
        Gpu.copy(cmd,upload,0,index,0,count*24);
    }
    static void uploadsReady(VkCommandBuffer cmd) {
        Gpu.barrier(cmd,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,
                BUILD|VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|AS_READ);
    }
    static void bottomReady(VkCommandBuffer cmd) {
        Gpu.barrier(cmd,BUILD,AS_WRITE,BUILD,AS_READ|AS_WRITE);
    }
    static void topReady(VkCommandBuffer cmd) {
        Gpu.barrier(cmd,BUILD,AS_WRITE,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,AS_READ);
    }

    private long scratch(VkCommandBuffer cmd,long size) {
        int alignment = gpu.scratchAlignment;
        long required = Math.max(size,256)+alignment;
        if (scratch==null || scratch.bytes<required) {
            var larger=gpu.buffer(Math.toIntExact(Math.max(required,8L<<20)),Gpu.STORAGE);
            if (scratch!=null) gpu.later(scratch::close);
            scratch=larger;
            scratchCursor=0;
        }
        long ptr=align(scratch.address+scratchCursor,alignment);
        if (ptr+size>scratch.address+scratch.bytes) {
            Gpu.barrier(cmd,BUILD,AS_READ|AS_WRITE,BUILD,AS_READ|AS_WRITE);
            ptr=align(scratch.address,alignment);
        }
        scratchCursor=ptr-scratch.address+size;
        return ptr;
    }
    static long align(long value,long alignment) { return (value+alignment-1)&-alignment; }

    final class Structure implements AutoCloseable {
        final long handle,address;
        final int capacity;
        Structure(Gpu.Buffer memory,int offset,int capacity,boolean top) {
            this.capacity=capacity;
            try (var s=MemoryStack.stackPush()) {
                var info=VkAccelerationStructureCreateInfoKHR.calloc(s).sType$Default()
                        .buffer(memory.handle).offset(offset).size(capacity)
                        .type(top ? VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR : VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR);
                var out=s.callocLong(1);
                Gpu.check(vkCreateAccelerationStructureKHR(gpu.d,info,null,out),"create AS");
                handle=out.get(0);
                address=vkGetAccelerationStructureDeviceAddressKHR(gpu.d,
                    VkAccelerationStructureDeviceAddressInfoKHR.calloc(s).sType$Default().accelerationStructure(handle));
                if (address==0) {
                    vkDestroyAccelerationStructureKHR(gpu.d,handle,null);
                    throw new IllegalStateException("AS has no device address");
                }
            }
        }
        @Override public void close() { vkDestroyAccelerationStructureKHR(gpu.d,handle,null); }
    }

    /** Slots are only recycled by the encoder after its timeline semaphore has completed. */
    final class Reusable implements AutoCloseable {
        private Gpu.Buffer memory;
        private Structure structure;
        Structure fit(Build b) {
            if (structure==null || structure.capacity<b.bytes) {
                close();
                int capacity=FreeList.padded(b.bytes + b.bytes/4L);
                memory=gpu.buffer(capacity,Gpu.AS);
                structure=new Structure(memory,0,capacity,b.top);
            }
            return structure;
        }
        @Override public void close() {
            if (structure!=null) { structure.close(); structure=null; }
            if (memory!=null) { memory.close(); memory=null; }
        }
    }

    /** This part of the AS ABI can be exercised without a driver or a VkDevice. */
    static class Inputs {
        final VkAccelerationStructureBuildGeometryInfoKHR.Buffer descriptors;
        final VkAccelerationStructureBuildRangeInfoKHR.Buffer ranges;
        final java.nio.IntBuffer counts;
        final boolean top;
        Inputs(MemoryStack stack,boolean top,int quads,int solid,boolean fastBuild,long indices) {
            this(stack,top,quads,solid,fastBuild,indices,false);
        }
        Inputs(MemoryStack stack,boolean top,int quads,int solid,boolean fastBuild,long indices,boolean classified) {
            this(stack,top,quads,solid,fastBuild,indices,classified,0);
        }
        Inputs(MemoryStack stack,boolean top,int quads,int solid,boolean fastBuild,long indices,boolean classified,int boxStride) {
            if (quads<0 || solid<0 || solid>quads || (!top && (quads==0 || (indices==0 && boxStride==0))))
                throw new IllegalArgumentException("Bad AS geometry counts");
            if (classified && (top || solid!=0)) throw new IllegalArgumentException("Expected unsorted actor quads");
            if (boxStride!=0 && (top || solid!=0 || classified || boxStride<24 || boxStride%8!=0))
                throw new IllegalArgumentException("Bad AABB geometry");
            this.top=top;
            int groups=classified || (!top && solid>0 && solid<quads) ? 2 : 1;
            var geometries=VkAccelerationStructureGeometryKHR.calloc(groups,stack);
            ranges=VkAccelerationStructureBuildRangeInfoKHR.calloc(groups,stack);
            counts=stack.callocInt(groups);
            for (int i=0;i<groups;i++) {
                var g=geometries.get(i).sType$Default();
                int count;
                if (top) {
                    count=quads; // Here "quads" is the instance count. An empty TLAS is valid.
                    g.geometryType(VK_GEOMETRY_TYPE_INSTANCES_KHR);
                    g.geometry().instances().sType$Default().arrayOfPointers(false);
                } else if (boxStride!=0) {
                    count=quads;
                    g.geometryType(VK_GEOMETRY_TYPE_AABBS_KHR);
                    g.geometry().aabbs().sType$Default().stride(boxStride);
                } else {
                    // Classified lists share the full vertex range. Keep the original
                    // primitive ID in both groups so the material lookup needs no remap.
                    int first=i==0 ? 0 : classified ? quads : solid;
                    int n=classified ? quads : groups==2 && i==0 ? solid : quads-first;
                    count=n*2;
                    g.geometryType(VK_GEOMETRY_TYPE_TRIANGLES_KHR);
                    // Each transparent terrain triangle contributes its optical
                    // depth once, even when the driver spatially splits a BLAS.
                    if(i==0 && (classified || solid>0)) g.flags(VK_GEOMETRY_OPAQUE_BIT_KHR);
                    else if(!fastBuild && !classified) g.flags(VK_GEOMETRY_NO_DUPLICATE_ANY_HIT_INVOCATION_BIT_KHR);
                    var tri=g.geometry().triangles().sType$Default().vertexFormat(VK_FORMAT_R32G32B32_SFLOAT)
                            .vertexStride(Geometry.STRIDE).maxVertex(quads*4-1).indexType(VK_INDEX_TYPE_UINT32);
                    tri.indexData().deviceAddress(indices+first*24L);
                }
                ranges.get(i).primitiveCount(count);
                counts.put(i,count);
            }
            descriptors=VkAccelerationStructureBuildGeometryInfoKHR.calloc(1,stack);
            descriptors.get(0).sType$Default()
                    .type(top ? VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR : VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                    .flags(fastBuild ? VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR : VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                    // LWJGL 3.4.3-mojang leaves this count untouched for pGeometries / ppGeometries.
                    .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR).geometryCount(groups).pGeometries(geometries);
        }
        void input(long address) {
            var desc=descriptors.get(0);
            var geometries=desc.pGeometries();
            for (int i=0;i<desc.geometryCount();i++) {
                var geometry=geometries.get(i).geometry();
                if (top) geometry.instances().data().deviceAddress(address);
                else if (geometries.get(i).geometryType()==VK_GEOMETRY_TYPE_AABBS_KHR)
                    geometry.aabbs().data().deviceAddress(address);
                else geometry.triangles().vertexData().deviceAddress(address);
            }
        }
    }
    final class Build extends Inputs {
        final int bytes;
        final long scratchBytes, updateScratchBytes;
        Build(MemoryStack stack,boolean top,int quads,int solid,boolean fastBuild) {
            this(stack,top,quads,solid,fastBuild,0);
        }
        Build(MemoryStack stack,boolean top,int quads,int solid,boolean fastBuild,long classifiedIndices) {
            this(stack,top,quads,solid,fastBuild,classifiedIndices,false);
        }
        Build(MemoryStack stack,boolean top,int quads,int solid,boolean fastBuild,long classifiedIndices,boolean updatable) {
            this(stack,top,quads,solid,fastBuild,classifiedIndices,updatable,0);
        }
        Build(MemoryStack stack,int boxes,int stride) {
            this(stack,false,boxes,0,true,0,false,stride);
        }
        private Build(MemoryStack stack,boolean top,int quads,int solid,boolean fastBuild,long classifiedIndices,
                      boolean updatable,int boxStride) {
            super(stack,top,quads,solid,fastBuild,top || boxStride!=0 ? 0 : classifiedIndices!=0 ? classifiedIndices : index.address,
                    classifiedIndices!=0,boxStride);
            var desc=descriptors.get(0);
            if (updatable) desc.flags(desc.flags()|VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_UPDATE_BIT_KHR);
            var size=VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
            vkGetAccelerationStructureBuildSizesKHR(gpu.d,VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
                    descriptors.get(0),counts,size);
            bytes=FreeList.padded(size.accelerationStructureSize());
            scratchBytes=size.buildScratchSize();
            updateScratchBytes=size.updateScratchSize();
        }
        void record(VkCommandBuffer cmd, Structure destination, long source) {
            record(cmd,destination,source,false);
        }
        void record(VkCommandBuffer cmd, Structure destination, long source, boolean refit) {
            try (var stack=MemoryStack.stackPush()) {
                var desc=descriptors.get(0).dstAccelerationStructure(destination.handle);
                if (refit) {
                    if ((desc.flags() & VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_UPDATE_BIT_KHR)==0)
                        throw new IllegalStateException("AS was not prepared for updates");
                    desc.mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_UPDATE_KHR).srcAccelerationStructure(destination.handle);
                }
                input(source);
                desc.scratchData().deviceAddress(scratch(cmd,refit ? updateScratchBytes : scratchBytes));
                vkCmdBuildAccelerationStructuresKHR(cmd,descriptors,stack.pointers(ranges.address()));
            }
        }
    }
    Structure rebuild(VkCommandBuffer cmd,Reusable slot,boolean top,int count,long source) {
        return rebuild(cmd,slot,top,count,source,0);
    }
    Structure rebuild(VkCommandBuffer cmd,Reusable slot,boolean top,int count,long source,long classifiedIndices) {
        try (var s=MemoryStack.stackPush()) {
            // The generated list is an index input, like the uploaded terrain indices.
            if (classifiedIndices!=0)
                Gpu.barrier(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                        BUILD,VK_ACCESS_SHADER_READ_BIT|AS_READ);
            Build b=new Build(s,top,count,0,!top && classifiedIndices==0,classifiedIndices);
            var result=slot.fit(b);
            b.record(cmd,result,source);
            return result;
        }
    }
    // Independent actor, body and hand BLAS builds can share a command.
    // Reserve their complete scratch range before assigning any address.
    final class Batch {
        private final MemoryStack stack;
        private final VkAccelerationStructureBuildGeometryInfoKHR.Buffer builds;
        private final org.lwjgl.PointerBuffer ranges;
        private long bytes;
        private boolean classified;

        Batch(MemoryStack stack) {
            this.stack=stack;
            builds=VkAccelerationStructureBuildGeometryInfoKHR.calloc(3,stack);
            ranges=stack.mallocPointer(3);
        }
        Structure add(Reusable slot,int count,long source,long indices) {
            classified|=indices!=0;
            var build=new Build(stack,false,count,0,indices==0,indices);
            var dst=slot.fit(build);
            build.input(source);
            var desc=build.descriptors.get(0).dstAccelerationStructure(dst.handle);
            desc.scratchData().deviceAddress(bytes);
            bytes+=align(Math.max(256,build.scratchBytes),gpu.scratchAlignment);
            builds.put(desc);
            ranges.put(build.ranges.address());
            return dst;
        }
        void record(VkCommandBuffer cmd) {
            if(builds.position()==0)return;
            if(classified)Gpu.barrier(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                    BUILD,VK_ACCESS_SHADER_READ_BIT|AS_READ);
            long base=scratch(cmd,bytes);
            builds.flip();
            for(int i=0;i<builds.limit();i++) {
                var address=builds.get(i).scratchData();
                address.deviceAddress(base+address.deviceAddress());
            }
            vkCmdBuildAccelerationStructuresKHR(cmd,builds,ranges.flip());
        }
    }

    static void forceOpaque(ByteBuffer instances, int id) {
        // Only the high byte of the second packed word stores instance flags.
        int flags = id * 64 + 52;
        instances.putInt(flags, instances.getInt(flags) | (VK_GEOMETRY_INSTANCE_FORCE_OPAQUE_BIT_KHR << 24));
    }
    static void writeInstance(ByteBuffer dst,int custom,int mask,long address,float x,float y,float z) {
        // VkAccelerationStructureInstanceKHR is row-major, followed by two 24+8 bitfield words.
        // Advance the mapped buffer once per instance. Write the full basis
        // and flags even if this slot was forced opaque on the previous frame.
        int base = dst.position();
        dst.putFloat(base,1).putLong(base+4,0L).putFloat(base+12,x);
        dst.putFloat(base+16,0).putFloat(base+20,1).putFloat(base+24,0).putFloat(base+28,y);
        dst.putLong(base+32,0L).putFloat(base+40,1).putFloat(base+44,z);
        dst.putInt(base+48,custom | (mask<<24));
        dst.putInt(base+52,VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR<<24);
        dst.putLong(base+56,address).position(base+64);
    }
    @Override public void close() {
        if (index!=null) index.close();
        if (scratch!=null) scratch.close();
    }
}
