package dev.voxlumen;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.*;
import org.lwjgl.vulkan.*;
import java.util.Set;

public final class Features {
    private Features() {}
    /** Requirements returned by SDK 310.9.16's Vulkan discovery API for Super Sampling. */
    public static FeatureSet dlss() {
        return new FeatureSet("VoxLumen / NVIDIA DLSS SR",
            Set.of("VK_NVX_binary_import","VK_NVX_image_view_handle",
                   "VK_KHR_buffer_device_address","VK_KHR_push_descriptor"),
            Set.of(new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT,"shaderStorageImageExtendedFormats"),
                   new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT,"shaderStorageImageWriteWithoutFormat"),
                   new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT,"bufferDeviceAddress")));
    }
    public static FeatureSet rayQueries() {
        var acceleration = new VulkanPNextStruct(VkPhysicalDeviceAccelerationStructureFeaturesKHR.class);
        var queries = new VulkanPNextStruct(VkPhysicalDeviceRayQueryFeaturesKHR.class);
        return new FeatureSet("VoxLumen / inline ray tracing",
            Set.of("VK_KHR_acceleration_structure", "VK_KHR_ray_query", "VK_KHR_deferred_host_operations"),
            Set.of(new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress"),
                   new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderSampledImageArrayNonUniformIndexing"),
                   new VulkanFeature(acceleration, "accelerationStructure"), new VulkanFeature(queries, "rayQuery")));
    }
}
