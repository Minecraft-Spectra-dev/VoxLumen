package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR;

/** Single source of truth for the per-frame set, its pool and the device checks. */
final class RayLayout {
    private RayLayout() {}
    private static final int AS=VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR;
    private static final int SSBO=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    private static final int IMAGES=VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE;
    private static final int OUTPUT=VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
    private static final int SAMPLER=VK_DESCRIPTOR_TYPE_SAMPLER;
    private static final int[] TYPES={AS,SSBO,IMAGES,SAMPLER,SSBO,SSBO,SSBO,OUTPUT,SSBO,SSBO,IMAGES,SAMPLER,SSBO,SSBO};
    private static final int[] POOL_TYPES={AS,SSBO,IMAGES,SAMPLER,OUTPUT};

    static int bindings() { return TYPES.length; }
    static int type(int binding) { return TYPES[binding]; }
    static int count(int binding) { return binding==2 ? Dynamic.TEXTURES : 1; }

    static int required(int type) {
        int total=0;
        for (int i=0;i<TYPES.length;i++) if (type==TYPES[i]) total+=count(i);
        return total;
    }

    static VkDescriptorPoolSize.Buffer pool(MemoryStack stack) {
        var sizes=VkDescriptorPoolSize.calloc(POOL_TYPES.length,stack);
        for (int i=0;i<POOL_TYPES.length;i++)
            sizes.get(i).type(POOL_TYPES[i]).descriptorCount(required(POOL_TYPES[i]));
        return sizes;
    }

    // VkPhysicalDeviceLimits exposes uint32_t values as signed Java ints. In particular
    // NVIDIA can report UINT32_MAX for maxPerStageResources and maxStorageBufferRange.
    static int hostRange(int raw) {
        return (int)Math.min(Integer.toUnsignedLong(raw),Integer.MAX_VALUE);
    }
    private static void require(String name,int raw,int minimum) {
        long value=Integer.toUnsignedLong(raw);
        if (value<minimum) {
            throw new UnsupportedOperationException("Vulkan "+name+" = "+value+"，需要至少 "+minimum+"。");
        }
    }
    static void validate(VkPhysicalDeviceLimits limits,VkPhysicalDeviceAccelerationStructurePropertiesKHR accel) {
        int images=required(IMAGES), buffers=required(SSBO), samplers=required(SAMPLER), structures=required(AS);
        require("maxPerStageDescriptorSampledImages",limits.maxPerStageDescriptorSampledImages(),images);
        require("maxDescriptorSetSampledImages",limits.maxDescriptorSetSampledImages(),images);
        require("maxPerStageDescriptorStorageBuffers",limits.maxPerStageDescriptorStorageBuffers(),buffers);
        require("maxDescriptorSetStorageBuffers",limits.maxDescriptorSetStorageBuffers(),buffers);
        require("maxPerStageDescriptorStorageImages",limits.maxPerStageDescriptorStorageImages(),required(OUTPUT));
        require("maxDescriptorSetStorageImages",limits.maxDescriptorSetStorageImages(),required(OUTPUT));
        require("maxPerStageDescriptorSamplers",limits.maxPerStageDescriptorSamplers(),samplers);
        require("maxDescriptorSetSamplers",limits.maxDescriptorSetSamplers(),samplers);
        require("maxPerStageDescriptorAccelerationStructures",accel.maxPerStageDescriptorAccelerationStructures(),structures);
        require("maxDescriptorSetAccelerationStructures",accel.maxDescriptorSetAccelerationStructures(),structures);
        // Use a conservative bound including every descriptor in the compute-only layout.
        require("maxPerStageResources",limits.maxPerStageResources(),images+buffers+samplers+structures+required(OUTPUT));
        require("maxStorageBufferRange",limits.maxStorageBufferRange(),Frame.SCENE_BYTES);
    }
}
