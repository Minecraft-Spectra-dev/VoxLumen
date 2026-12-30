package dev.voxlumen;

import com.mojang.renderpearl.backend.vulkan.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;
import java.io.*;
import java.nio.*;
import static org.lwjgl.vulkan.VK12.*;
import static org.lwjgl.vulkan.KHRAccelerationStructure.*;

/** Uses the game's device and submission lifetime. No second Vulkan instance, readback or queue idle. */
public final class Gpu {
    static final int INPUT = VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
    static final int STORAGE = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
    static final int AS = VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR;
    static final int UPLOAD = VK_BUFFER_USAGE_TRANSFER_SRC_BIT, COPY = VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    final VkDevice d;
    final VulkanCommandEncoder encoder;
    final int graphicsFamily;
    final VkQueue computeQueue;
    final int computeFamily;
    final int scratchAlignment, maxStorage;
    final float nsPerTick;
    final int timeBits;
    private final int[] memory;
    private final java.util.function.Consumer<Runnable> retire;
    Gpu(VulkanDevice backend) {
        this(backend.vkDevice(), backend.graphicsQueue().queueFamilyIndex(),
                backend.computeQueue() != null ? backend.computeQueue().vkQueue() : null,
                backend.computeQueue() != null ? backend.computeQueue().queueFamilyIndex() : -1,
                backend.createCommandEncoder(), null);
    }
    Gpu(VkDevice device, int queueFamily, VulkanCommandEncoder encoder, java.util.function.Consumer<Runnable> retire) {
        this(device, queueFamily, null, -1, encoder, retire);
    }
    Gpu(VkDevice device, int queueFamily, VkQueue computeQueue, int computeFamily,
        VulkanCommandEncoder encoder, java.util.function.Consumer<Runnable> retire) {
        d = device;
        this.graphicsFamily = queueFamily;
        this.computeQueue = computeQueue;
        this.computeFamily = computeFamily;
        this.encoder = encoder;
        this.retire = retire;
        try (var stack = MemoryStack.stackPush()) {
            var pd = d.getPhysicalDevice();
            var mp = VkPhysicalDeviceMemoryProperties.calloc(stack);
            vkGetPhysicalDeviceMemoryProperties(pd, mp);
            memory = new int[mp.memoryTypeCount()];
            for (int i=0;i<memory.length;i++) memory[i]=mp.memoryTypes(i).propertyFlags();
            var accel = VkPhysicalDeviceAccelerationStructurePropertiesKHR.calloc(stack).sType$Default();
            var properties = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(accel);
            vkGetPhysicalDeviceProperties2(pd,properties);
            if (properties.properties().deviceType()==VK_PHYSICAL_DEVICE_TYPE_CPU)
                throw new UnsupportedOperationException("VoxLumen requires hardware ray queries, CPU Vulkan is unsupported");
            var limits = properties.properties().limits();
            scratchAlignment = accel.minAccelerationStructureScratchOffsetAlignment();
            maxStorage = RayLayout.hostRange(limits.maxStorageBufferRange());
            nsPerTick = limits.timestampPeriod();
            Config.LOG.info("VoxLumen Vulkan limits | maxPerStageResources={} | sampledImages={} | storageBuffers={} | maxStorageBufferRange={}",
                    Integer.toUnsignedLong(limits.maxPerStageResources()),
                    Integer.toUnsignedLong(limits.maxPerStageDescriptorSampledImages()),
                    Integer.toUnsignedLong(limits.maxPerStageDescriptorStorageBuffers()),
                    Integer.toUnsignedLong(limits.maxStorageBufferRange()));
            RayLayout.validate(limits,accel);
            var count = stack.ints(0);
            vkGetPhysicalDeviceQueueFamilyProperties(pd,count,null);
            var queues = VkQueueFamilyProperties.calloc(count.get(0),stack);
            vkGetPhysicalDeviceQueueFamilyProperties(pd,count,queues);
            var queue = queues.get(queueFamily);
            if ((queue.queueFlags() & VK_QUEUE_COMPUTE_BIT)==0) throw new UnsupportedOperationException("Graphics queue lacks compute");
            timeBits = queue.timestampValidBits();
            Config.LOG.info("VoxLumen Vulkan device {} / scratch alignment {} / timestamp bits {}",
                    properties.properties().deviceNameString(),scratchAlignment,timeBits);
        }
    }
    boolean hasAsyncCompute() {
        return computeQueue != null && computeFamily >= 0 && computeFamily != graphicsFamily;
    }
    int[] sharedFamilies() {
        return hasAsyncCompute() ? new int[]{graphicsFamily, computeFamily} : null;
    }
    static void check(int result,String operation) {
        if (result != VK_SUCCESS) throw new IllegalStateException("VoxLumen: "+operation+" failed, VkResult "+result);
    }
    int memoryType(int allowed,int flags) {
        return selectMemoryType(memory,allowed,flags,0);
    }
    static int selectMemoryType(int[] types,int allowed,int required,int preferred) {
        int first=-1;
        for (int i=0;i<types.length;i++) {
            if ((allowed & (1<<i))==0 || (types[i]&required)!=required) continue;
            if ((types[i]&preferred)==preferred) return i;
            if (first<0) first=i;
        }
        if (first>=0) return first;
        throw new IllegalStateException("VoxLumen: no compatible memory type for flags "+required);
    }
    void later(Runnable action) {
        if (retire!=null) retire.accept(action); else encoder.queueForDestroy(action::run);
    }

    final class Buffer implements AutoCloseable {
        final long handle, allocation, address;
        final int bytes;
        final ByteBuffer mapped;
        private boolean closed;
        Buffer(int bytes,int usage,boolean host,int preferred) {
            this.bytes=bytes;
            long buffer=0, mem=0;
            try (var s=MemoryStack.stackPush()) {
                var value=s.callocLong(1);
                var info=VkBufferCreateInfo.calloc(s).sType$Default().size(bytes)
                        .usage(usage|VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT).sharingMode(VK_SHARING_MODE_EXCLUSIVE);
                check(vkCreateBuffer(d,info,null,value),"create buffer");
                handle=buffer=value.get(0);
                var req=VkMemoryRequirements.calloc(s);
                vkGetBufferMemoryRequirements(d,handle,req);
                int flags=host ? VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT|VK_MEMORY_PROPERTY_HOST_COHERENT_BIT : VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
                var addressFlag=VkMemoryAllocateFlagsInfo.calloc(s).sType$Default().flags(VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT);
                int type=selectMemoryType(memory,req.memoryTypeBits(),flags,preferred);
                var alloc=VkMemoryAllocateInfo.calloc(s).sType$Default().pNext(addressFlag)
                        .allocationSize(req.size()).memoryTypeIndex(type);
                int result=vkAllocateMemory(d,alloc,null,value);
                if (preferred!=0 && (result==VK_ERROR_OUT_OF_DEVICE_MEMORY || result==VK_ERROR_OUT_OF_HOST_MEMORY)) {
                    int fallback=memoryType(req.memoryTypeBits(),flags);
                    if (type!=fallback) result=vkAllocateMemory(d,alloc.memoryTypeIndex(fallback),null,value);
                }
                check(result,"allocate "+req.size()+" bytes");
                allocation=mem=value.get(0);
                check(vkBindBufferMemory(d,handle,allocation,0),"bind memory");
                address=vkGetBufferDeviceAddress(d,VkBufferDeviceAddressInfo.calloc(s).sType$Default().buffer(handle));
                if (address==0) throw new IllegalStateException("Vulkan returned a null buffer address");
                if (host) {
                    var ptr=s.callocPointer(1);
                    check(vkMapMemory(d,allocation,0,bytes,0,ptr),"map upload");
                    mapped=MemoryUtil.memByteBuffer(ptr.get(0),bytes).order(ByteOrder.nativeOrder());
                } else mapped=null;
            } catch (Throwable t) {
                if (buffer!=0) vkDestroyBuffer(d,buffer,null);
                if (mem!=0) vkFreeMemory(d,mem,null);
                throw t;
            }
        }
        public void close() {
            if (closed) return;
            closed=true;
            if (mapped!=null) vkUnmapMemory(d,allocation);
            vkDestroyBuffer(d,handle,null);
            vkFreeMemory(d,allocation,null);
        }
    }

    Buffer buffer(int size,int usage) { return new Buffer(size,usage,false,0); }
    Buffer upload(int size,int usage) { return new Buffer(size,usage,true,0); }
    // The CPU reads back the frame header and edits dynamic vertices before
    // submission. Write-combined mappings make those reads especially costly.
    Buffer frameUpload(int size) { return new Buffer(size,UPLOAD,true,VK_MEMORY_PROPERTY_HOST_CACHED_BIT); }
    static void copy(VkCommandBuffer cmd, Buffer from, long src, Buffer to, long dst, long bytes) {
        if (src<0 || dst<0 || bytes<=0 || src+bytes>from.bytes || dst+bytes>to.bytes)
            throw new IllegalArgumentException("Out-of-bounds GPU upload");
        try (var s=MemoryStack.stackPush()) {
            var region=VkBufferCopy.calloc(1,s).srcOffset(src).dstOffset(dst).size(bytes);
            vkCmdCopyBuffer(cmd,from.handle,to.handle,region);
        }
    }
    static void barrier(VkCommandBuffer cmd,int src,int srcAccess,int dst,int dstAccess) {
        try (var s=MemoryStack.stackPush()) {
            var b=VkMemoryBarrier.calloc(1,s).sType$Default().srcAccessMask(srcAccess).dstAccessMask(dstAccess);
            vkCmdPipelineBarrier(cmd,src,dst,0,b,null,null);
        }
    }
    static void sync(VkCommandBuffer cmd) {
        try (var s=MemoryStack.stackPush()) { VulkanCommandEncoder.memoryBarrier(cmd,s); }
    }
    static byte[] program(String name) throws IOException {
        try (var input=Gpu.class.getResourceAsStream("/voxlumen/"+name+".spv")) {
            if (input==null) throw new IllegalStateException("Missing SPIR-V: "+name);
            return input.readAllBytes();
        }
    }
    long pipeline(long layout,String name) {
        long prepared = Pipelines.take(d,name);
        if (prepared != VK_NULL_HANDLE) return prepared;
        try { return pipeline(d,Pipelines.cache(d),layout,name,program(name),false); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }
    static long pipeline(VkDevice d,long cache,long layout,String name,byte[] bytes,boolean cachedOnly) {
        ByteBuffer code=MemoryUtil.memAlloc(bytes.length);
        try {
            return pipeline(d,cache,layout,name,code.put(bytes).flip(),cachedOnly);
        } finally { MemoryUtil.memFree(code); }
    }
    // NRD owns the SPIR-V returned by its SDK and supplies a separate descriptor layout.
    static long pipeline(VkDevice d,long cache,long layout,String name,ByteBuffer code) {
        return pipeline(d,cache,layout,name,code,false);
    }
    private static long pipeline(VkDevice d,long cache,long layout,String name,ByteBuffer code,boolean cachedOnly) {
        try (var s=MemoryStack.stackPush()) {
            var value=s.callocLong(1);
            var create=VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(code);
            check(vkCreateShaderModule(d,create,null,value),"create "+name);
            long module=value.get(0);
            try {
                var info=VkComputePipelineCreateInfo.calloc(1,s).sType$Default().layout(layout);
                info.stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(s.UTF8("main"));
                if (cachedOnly) info.flags(EXTPipelineCreationCacheControl.VK_PIPELINE_CREATE_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT_EXT);
                int result=vkCreateComputePipelines(d,cache,info,null,value);
                if (cachedOnly && result==EXTPipelineCreationCacheControl.VK_PIPELINE_COMPILE_REQUIRED_EXT) return VK_NULL_HANDLE;
                check(result,"compute "+name);
                return value.get(0);
            } finally { vkDestroyShaderModule(d,module,null); }
        }
    }
}
