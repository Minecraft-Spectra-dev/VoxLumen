package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;
import static org.lwjgl.vulkan.KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;

/** A moving red mesh on a blue sky. Read every interpolated row, including the trailing real frame. */
final class FrameGenerationProbe implements AutoCloseable {
    private final Gpu.Buffer rows;
    private final int width, height, multiplier;
    private double previous;
    private int checked, generatedCount;
    private double maxOffset;

    FrameGenerationProbe(Gpu gpu, int width, int height, int multiplier) {
        this.width = width;
        this.height = height;
        this.multiplier = multiplier;
        rows = gpu.upload((width + 1) * 4 * (multiplier + 1), VK_BUFFER_USAGE_TRANSFER_DST_BIT);
    }

    void copy(VkCommandBuffer cmd, long real, StorageImage[] generated, int count) {
        generatedCount = count;
        if (count != 0 && count != multiplier - 1) throw new AssertionError("Wrong FG multiplier: " + (count + 1));
        try (var stack = MemoryStack.stackPush()) {
            var region = sampleRegion(stack, false);
            for (int i = 0; i <= count; i++) {
                copyRow(cmd, i == count ? real : generated[i].image, VK_IMAGE_LAYOUT_GENERAL, region, i);
            }
        }
    }

    /** The mock swapchain is a ring. Its preceding image is the previous real frame. */
    void copyPresented(VkCommandBuffer cmd, long[] images, int firstGenerated) {
        if (images.length <= multiplier) throw new AssertionError("Previous real image already overwritten");
        try (var stack = MemoryStack.stackPush()) {
            var region = sampleRegion(stack, true);
            var barrier = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                    .srcAccessMask(0).dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT)
                    .oldLayout(VK_IMAGE_LAYOUT_PRESENT_SRC_KHR).newLayout(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            barrier.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            for (int i = 0; i <= multiplier; i++) {
                long image = images[Math.floorMod(firstGenerated - 1 + i, images.length)];
                barrier.image(image);
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                        0, null, null, barrier);
                copyRow(cmd, image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, region, i);
            }
        }
    }

    private VkBufferImageCopy.Buffer sampleRegion(MemoryStack stack, boolean flip) {
        var region = VkBufferImageCopy.calloc(2, stack);
        var row = region.get(0);
        row.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
        row.imageOffset().set(0, flip ? height - 1 - height / 2 : height / 2, 0);
        row.imageExtent().set(width, 1, 1);
        var sky = region.get(1);
        sky.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
        sky.imageOffset().set(width / 10, flip ? height - 1 - height * 8 / 10 : height * 8 / 10, 0);
        sky.imageExtent().set(1, 1, 1);
        return region;
    }

    private void copyRow(VkCommandBuffer cmd, long image, int layout, VkBufferImageCopy.Buffer region, int i) {
        long base = 4L * (width + 1) * i;
        region.get(0).bufferOffset(base);
        region.get(1).bufferOffset(base + 4L * width);
        vkCmdCopyImageToBuffer(cmd, image, layout, rows.handle, region);
    }

    private static int unpackGenerated(int pixel, int format) {
        if (format == VK_FORMAT_B8G8R8A8_UNORM) {
            return (pixel & 0xff00ff00) | ((pixel & 255) << 16) | ((pixel >>> 16) & 255);
        }
        if (format != VK_FORMAT_B10G11R11_UFLOAT_PACK32) return pixel;
        // Unsigned 11/11/10 floats use the same five exponent bits as float16.
        int r = Math.round(255 * Float.float16ToFloat((short) ((pixel & 2047) << 4)));
        int g = Math.round(255 * Float.float16ToFloat((short) (((pixel >>> 11) & 2047) << 4)));
        int b = Math.round(255 * Float.float16ToFloat((short) ((pixel >>> 22) << 5)));
        return 0xff000000 | Math.clamp(b, 0, 255) << 16 | Math.clamp(g, 0, 255) << 8 | Math.clamp(r, 0, 255);
    }

    private double center(int row, int format) {
        int offset = 4 * row * (width + 1);
        int mesh = unpackGenerated(rows.mapped.getInt(offset + 4 * (width / 2)), format);
        int sky = unpackGenerated(rows.mapped.getInt(offset + 4 * width), format);
        if ((mesh & 255) <= ((mesh >>> 16) & 255) + 30 || (sky & 255) >= ((sky >>> 16) & 255))
            throw new AssertionError("FG image did not preserve the red mesh and blue sky");
        long weighted = 0, total = 0;
        for (int x = 0; x < width; x++) {
            int color = unpackGenerated(rows.mapped.getInt(offset + x * 4), format);
            int weight = Math.max(0, (color & 255) - ((color >>> 16) & 255) - 65);
            total += weight;
            weighted += (long) x * weight;
        }
        if (total == 0) throw new AssertionError("Missing red mesh");
        return (double) weighted / total;
    }

    void checkFrame(int frame, int format) {
        if (generatedCount != (frame == 0 ? 0 : multiplier - 1))
            throw new AssertionError("Missing FG outputs at frame " + frame);
        double current = center(generatedCount, VK_FORMAT_R8G8B8A8_UNORM);
        // Allow one pair to initialize the provider's history. Follow the measured endpoints,
        // since the exact subpixel position varies slightly with reconstruction and jitter.
        if (frame >= 2) checkSpan(previous, current, 0, format);
        previous = current;
    }

    void checkPresented() {
        int format = VK_FORMAT_B8G8R8A8_UNORM;
        checkSpan(center(0, format), center(multiplier, format), 1, format);
        if (checked != multiplier - 1 || maxOffset > .24) {
            throw new AssertionError("Presented interpolation phase error: " + maxOffset);
        }
    }

    private void checkSpan(double from, double to, int start, int format) {
        if (!(from - to > 5)) throw new AssertionError("Real frames failed to move: " + from + " -> " + to);
        double last = from;
        for (int i = 0; i < multiplier - 1; i++) {
            double x = center(start + i, format);
            double phase = (from - x) / (from - to);
            if (!(x < last && x > to)) throw new AssertionError(
                    "Repeated or unordered FG sample " + checked + ": " + last + " -> " + x + " -> " + to);
            maxOffset = Math.max(maxOffset, Math.abs(phase - (i + 1.0) / multiplier));
            last = x;
            checked++;
        }
    }

    void finish(int frames) {
        if (checked == 0 || checked != (frames - 2) * (multiplier - 1) || maxOffset > .24)
            throw new AssertionError("Missing/interpolation phase error: " + checked + " images, " + maxOffset);
        System.out.printf(java.util.Locale.ROOT, "  FG motion PASS %dx: %d ordered samples, max phase error %.3f%n",
                multiplier, checked, maxOffset);
    }

    @Override public void close() { rows.close(); }
}
