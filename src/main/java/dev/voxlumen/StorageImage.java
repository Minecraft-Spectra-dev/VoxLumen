package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;

/** A device-local image with one color subresource. */
final class StorageImage implements AutoCloseable {
    private final Gpu gpu;
    long image, memory, view;
    final int width, height, format;
    private int layout = VK_IMAGE_LAYOUT_UNDEFINED;

    StorageImage(Gpu gpu, int width, int height, int format, int usage) {
        this(gpu, width, height, 1, format, usage, null);
    }

    StorageImage(Gpu gpu, int width, int height, int depth, int format, int usage) {
        this(gpu, width, height, depth, format, usage, null);
    }

    StorageImage(Gpu gpu, int width, int height, int format, int usage, int[] sharedFamilies) {
        this(gpu, width, height, 1, format, usage, sharedFamilies);
    }

    StorageImage(Gpu gpu, int width, int height, int depth, int format, int usage, int[] sharedFamilies) {
        this.gpu = gpu;
        this.width = width;
        this.height = height;
        this.format = format;
        try (var s = MemoryStack.stackPush()) {
            var out = s.callocLong(1);
            boolean concurrent = sharedFamilies != null && sharedFamilies.length >= 2;
            var ci = VkImageCreateInfo.calloc(s).sType$Default().imageType(depth > 1 ? VK_IMAGE_TYPE_3D : VK_IMAGE_TYPE_2D)
                    .format(format).mipLevels(1).arrayLayers(1).samples(VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK_IMAGE_TILING_OPTIMAL).usage(usage)
                    .sharingMode(concurrent ? VK_SHARING_MODE_CONCURRENT : VK_SHARING_MODE_EXCLUSIVE)
                    .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            if (concurrent) {
                ci.pQueueFamilyIndices(s.ints(sharedFamilies));
            }
            ci.extent().set(width, height, depth);
            Gpu.check(vkCreateImage(gpu.d, ci, null, out), "create image");
            image = out.get(0);
            var req = VkMemoryRequirements.calloc(s);
            vkGetImageMemoryRequirements(gpu.d, image, req);
            var ai = VkMemoryAllocateInfo.calloc(s).sType$Default().allocationSize(req.size())
                    .memoryTypeIndex(gpu.memoryType(req.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT));
            Gpu.check(vkAllocateMemory(gpu.d, ai, null, out), "image allocation");
            memory = out.get(0);
            Gpu.check(vkBindImageMemory(gpu.d, image, memory, 0), "bind image memory");
            var vi = VkImageViewCreateInfo.calloc(s).sType$Default().image(image)
                    .viewType(depth > 1 ? VK_IMAGE_VIEW_TYPE_3D : VK_IMAGE_VIEW_TYPE_2D).format(format);
            vi.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            Gpu.check(vkCreateImageView(gpu.d, vi, null, out), "image view");
            view = out.get(0);
        } catch (Throwable e) {
            close();
            throw e;
        }
    }

    int layout() { return layout; }

    void transition(VkCommandBuffer cmd, int next) {
        if (layout == next) return;
        try (var s = MemoryStack.stackPush()) {
            var b = VkImageMemoryBarrier.calloc(1, s).sType$Default()
                    .oldLayout(layout).newLayout(next).image(image)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .srcAccessMask(layout == VK_IMAGE_LAYOUT_UNDEFINED ? 0 : VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
                    .dstAccessMask(next == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL ? VK_ACCESS_SHADER_READ_BIT :
                            VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
            b.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, null, b);
            layout = next;
        }
    }

    @Override
    public void close() {
        if (view != 0) vkDestroyImageView(gpu.d, view, null);
        if (image != 0) vkDestroyImage(gpu.d, image, null);
        if (memory != 0) vkFreeMemory(gpu.d, memory, null);
        view = image = memory = 0;
    }
}
