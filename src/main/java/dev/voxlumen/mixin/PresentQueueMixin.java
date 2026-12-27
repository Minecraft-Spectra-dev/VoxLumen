package dev.voxlumen.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import dev.voxlumen.PresentQueue;
import org.lwjgl.PointerBuffer;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(VulkanBackend.class)
abstract class PresentQueueMixin {
    @Redirect(method = "createDevice(Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;"
            + "Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;)Lorg/lwjgl/vulkan/VkDevice;",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VK12;vkCreateDevice("
                    + "Lorg/lwjgl/vulkan/VkPhysicalDevice;Lorg/lwjgl/vulkan/VkDeviceCreateInfo;"
                    + "Lorg/lwjgl/vulkan/VkAllocationCallbacks;Lorg/lwjgl/PointerBuffer;)I"), require = 0)
    private static int vl$createWithPresentQueue(VkPhysicalDevice physical, VkDeviceCreateInfo create,
                                                VkAllocationCallbacks callbacks, PointerBuffer out) {
        return PresentQueue.createDevice(physical, create, callbacks, out);
    }
}
