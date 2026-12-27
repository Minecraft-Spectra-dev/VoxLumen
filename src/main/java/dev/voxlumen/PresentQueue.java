package dev.voxlumen;

import org.lwjgl.PointerBuffer;
import org.lwjgl.sdl.SDLVulkan;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import static org.lwjgl.vulkan.KHRSurface.vkGetPhysicalDeviceSurfaceSupportKHR;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Reserve a spare queue in an existing RenderPearl family. A paced present on the
 * graphics queue can otherwise sit behind the next world's entire RT workload.
 */
public final class PresentQueue {
    private record Allocation(long device, int family, int index) {}
    private static volatile Allocation allocation;

    private PresentQueue() {}

    static int score(int flags, int requested, int available) {
        if (requested < 1 || requested >= available || (flags & VK_QUEUE_COMPUTE_BIT) == 0) return 0;
        return (flags & VK_QUEUE_GRAPHICS_BIT) == 0 ? 2 : 1;
    }

    public static int createDevice(VkPhysicalDevice physical, VkDeviceCreateInfo create,
                                   VkAllocationCallbacks callbacks, PointerBuffer out) {
        allocation = null;
        if (!System.getProperty("os.name", "").startsWith("Windows")) {
            return vkCreateDevice(physical, create, callbacks, out);
        }
        try (var stack = MemoryStack.stackPush()) {
            var count = stack.ints(0);
            vkGetPhysicalDeviceQueueFamilyProperties(physical, count, null);
            var families = VkQueueFamilyProperties.calloc(count.get(0), stack);
            vkGetPhysicalDeviceQueueFamilyProperties(physical, count, families);
            var queues = create.pQueueCreateInfos();
            VkDeviceQueueCreateInfo chosen = null;
            int best = 0;
            for (var queue : queues) {
                int family = queue.queueFamilyIndex();
                if (queue.flags() != 0 || queue.pNext() != 0L || family >= count.get(0)) continue;
                var props = families.get(family);
                int score = score(props.queueFlags(), queue.queueCount(), props.queueCount());
                if (score > best && SDLVulkan.SDL_Vulkan_GetPresentationSupport(physical.getInstance(), physical, family)) {
                    chosen = queue;
                    best = score;
                }
            }
            if (chosen != null) {
                int family = chosen.queueFamilyIndex();
                int index = chosen.queueCount();
                var priorities = chosen.pQueuePriorities();
                var extended = stack.mallocFloat(index + 1);
                extended.put(priorities.duplicate()).put(1f).flip();
                int result;
                chosen.pQueuePriorities(extended);
                try {
                    result = vkCreateDevice(physical, create, callbacks, out);
                } finally {
                    chosen.pQueuePriorities(priorities);
                }
                if (result == VK_SUCCESS) {
                    allocation = new Allocation(out.get(out.position()), family, index);
                    return result;
                }
                Config.LOG.warn("Extra presentation queue unavailable ({}), retrying original queue setup", result);
            }
        }
        return vkCreateDevice(physical, create, callbacks, out);
    }

    static VkQueue select(VkQueue graphics, int graphicsFamily, int computeFamily, long surface) {
        var slot = allocation;
        var device = graphics.getDevice();
        if (slot == null || slot.device != device.address()
                || (slot.family != graphicsFamily && slot.family != computeFamily)) return graphics;
        try (var stack = MemoryStack.stackPush()) {
            var supported = stack.ints(VK_FALSE);
            if (vkGetPhysicalDeviceSurfaceSupportKHR(device.getPhysicalDevice(), slot.family, surface, supported)
                    != VK_SUCCESS || supported.get(0) == VK_FALSE) return graphics;
            var ptr = stack.callocPointer(1);
            vkGetDeviceQueue(device, slot.family, slot.index, ptr);
            if (ptr.get(0) == 0L) return graphics;
            var queue = new VkQueue(ptr.get(0), device);
            if (Reflex.isDeviceSupported(device)) {
                var type = VkOutOfBandQueueTypeInfoNV.calloc(stack).sType$Default()
                        .queueType(NVLowLatency2.VK_OUT_OF_BAND_QUEUE_TYPE_PRESENT_NV);
                NVLowLatency2.vkQueueNotifyOutOfBandNV(queue, type);
            }
            Config.LOG.info("VoxLumen dedicated presentation queue | family={} index={}", slot.family, slot.index);
            return queue;
        }
    }
}
