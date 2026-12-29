package dev.voxlumen;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.*;
import org.lwjgl.vulkan.*;
import java.util.Set;

public final class Features {
    private Features() {}

    public static FeatureSet nrd() {
        return new FeatureSet("VoxLumen / NRD", Set.of(),
            Set.of(new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderStorageImageExtendedFormats"),
                   new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderStorageImageWriteWithoutFormat")));
    }

    /** Requirements returned by SDK 310.9.16's Vulkan discovery API for DLSS SR & DLSS-RR. */
    public static FeatureSet dlss() {
        return new FeatureSet("VoxLumen / NVIDIA DLSS SR & RR",
            Set.of("VK_NVX_binary_import", "VK_NVX_image_view_handle",
                   "VK_KHR_buffer_device_address", "VK_KHR_push_descriptor"),
            Set.of(new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderStorageImageExtendedFormats"),
                   new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderStorageImageWriteWithoutFormat"),
                   new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress")));
    }

    /** Optional optical-flow capability required by NVIDIA DLSS Frame Generation (RTX 40/50). */
    public static FeatureSet dlssFg() {
        var opticalFlow = new VulkanPNextStruct(VkPhysicalDeviceOpticalFlowFeaturesNV.class);
        return new FeatureSet("VoxLumen / NVIDIA DLSS Frame Generation",
            Set.of("VK_NV_optical_flow", "VK_KHR_format_feature_flags2"),
            Set.of(new VulkanFeature(opticalFlow, "opticalFlow")));
    }

    /** Optional native Vulkan NVIDIA Reflex low-latency extension (VK_NV_low_latency2 + VK_KHR_present_id). */
    public static FeatureSet reflex() {
        var presentId = new VulkanPNextStruct(VkPhysicalDevicePresentIdFeaturesKHR.class);
        return new FeatureSet("VoxLumen / NVIDIA Reflex Low Latency",
            Set.of("VK_NV_low_latency2", "VK_KHR_present_id"),
            Set.of(new VulkanFeature(presentId, "presentId")));
    }

    /** Core Vulkan 1.2 shader features recommended by AMD FidelityFX FSR 3.1 & FSR-FG. */
    public static FeatureSet fsr() {
        return new FeatureSet("VoxLumen / AMD FidelityFX FSR",
            Set.of("VK_KHR_format_feature_flags2"),
            Set.of(new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderInt16"),
                   new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderStorageImageExtendedFormats"),
                   new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderStorageImageWriteWithoutFormat"),
                   new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderFloat16"),
                   new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderInt8")));
    }

    /** Additional Vulkan extensions required when RDNA 4 FSR 4 provider is selected at runtime. */
    public static FeatureSet fsr4() {
        var derivatives = new VulkanPNextStruct(VkPhysicalDeviceComputeShaderDerivativesFeaturesKHR.class);
        var subgroup = new VulkanPNextStruct(VkPhysicalDeviceSubgroupSizeControlFeaturesEXT.class);
        return new FeatureSet("VoxLumen / AMD FSR 4",
            Set.of("VK_KHR_compute_shader_derivatives", "VK_EXT_subgroup_size_control"),
            Set.of(new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "descriptorBindingPartiallyBound"),
                   new VulkanFeature(derivatives, "computeDerivativeGroupLinear"),
                   new VulkanFeature(subgroup, "subgroupSizeControl")));
    }

    public static FeatureSet pipelineCacheControl() {
        var control = new VulkanPNextStruct(VkPhysicalDevicePipelineCreationCacheControlFeaturesEXT.class);
        return new FeatureSet("VoxLumen / pipeline creation cache control",
                Set.of("VK_EXT_pipeline_creation_cache_control"),
                Set.of(new VulkanFeature(control, "pipelineCreationCacheControl")));
    }

    public static FeatureSet rayQueries() {
        var acceleration = new VulkanPNextStruct(VkPhysicalDeviceAccelerationStructureFeaturesKHR.class);
        var queries = new VulkanPNextStruct(VkPhysicalDeviceRayQueryFeaturesKHR.class);
        return new FeatureSet("VoxLumen / inline ray tracing",
            Set.of("VK_KHR_acceleration_structure", "VK_KHR_ray_query", "VK_KHR_deferred_host_operations"),
            Set.of(new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress"),
                   new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderSampledImageArrayNonUniformIndexing"),
                   new VulkanFeature(acceleration, "accelerationStructure"),
                   new VulkanFeature(queries, "rayQuery")));
    }
}
