package dev.voxlumen;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.voxlumen.mixin.DeviceAccess;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import static org.lwjgl.vulkan.VK12.*;

/** Retain the opaque surface before a provider reuses both attachments for water. */
public final class DistantOpaque implements AutoCloseable {
    private VulkanGpuTextureView color, depth;
    private boolean ready, warned, recordFailed;
    private Copies copies;
    private GpuDevice owner;

    public void reset() { ready = false; }
    public VulkanGpuTextureView color() { return ready ? color : null; }
    public VulkanGpuTextureView depth() { return ready ? depth : null; }

    private static boolean usable(GpuTextureView view, GpuFormat format) {
        return view != null && !view.isClosed() && !view.texture().isClosed() && view.texture().getFormat() == format
                && (view.texture().usage() & GpuTexture.USAGE_COPY_SRC) != 0;
    }

    private static VulkanGpuTextureView allocate(String label, GpuFormat format, int width, int height) {
        var device = RenderSystem.getDevice();
        var texture = device.createTexture(label, GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
                format, width, height, 1, 1);
        try {
            return (VulkanGpuTextureView)device.createTextureView(texture);
        } catch (RuntimeException | Error e) {
            texture.close();
            throw e;
        }
    }

    /** Called between render passes on the render thread. No CPU readback or device wait. */
    public boolean capture(GpuTextureView source, GpuTextureView z) {
        return capture(source, z, false);
    }

    boolean capture(GpuTextureView source, GpuTextureView z, boolean reuse) {
        ready = false;
        if (!usable(source, GpuFormat.RGBA8_UNORM) || !usable(z, GpuFormat.D32_FLOAT)) return false;
        int w = source.getWidth(0), h = source.getHeight(0);
        if (w != z.getWidth(0) || h != z.getHeight(0)) return false;
        try {
            var current = RenderSystem.getDevice();
            if (owner != current || color == null || depth == null || color.getWidth(0) != w || color.getHeight(0) != h) {
                close();
                owner = current;
                color = allocate("VoxLumen LOD bed", GpuFormat.RGBA8_UNORM, w, h);
                depth = allocate("VoxLumen LOD bed depth", GpuFormat.D32_FLOAT, w, h);
            }
            if (!reuse || recordFailed || !(current instanceof DeviceAccess front)
                    || !(front.vl$backend() instanceof VulkanDevice device) || !replay(device, source, z, w, h)) {
                var encoder = current.createCommandEncoder();
                encoder.copyTextureToTexture(source.texture(), color.texture(), 0, 0, 0, 0, 0, w, h);
                encoder.copyTextureToTexture(z.texture(), depth.texture(), 0, 0, 0, 0, 0, w, h);
            }
            ready = true;
        } catch (RuntimeException | LinkageError e) {
            if (!warned) Config.LOG.warn("Could not capture the opaque LOD surface", e);
            warned = true;
            close();
        }
        return ready;
    }

    // RenderPearl's textures have immutable image handles. Do not retain
    // commands for a third-party view or texture that could redirect them.
    private static boolean stable(GpuTextureView view) {
        return view.getClass() == VulkanGpuTextureView.class && view.baseMipLevel() == 0
                && view.texture().getClass() == VulkanGpuTexture.class && view.texture().getDepthOrLayers() == 1;
    }

    // The provider can replace the main target without resizing it. Match
    // texture objects, not recycled VkImage handles. Destination replacements
    // always retire this recording in close() before releasing their views.
    private boolean replay(VulkanDevice device, GpuTextureView source, GpuTextureView z, int w, int h) {
        if (!stable(source) || !stable(z) || !stable(color) || !stable(depth)) return false;
        var rgb = ((VulkanGpuTextureView)source).texture();
        var raw = ((VulkanGpuTextureView)z).texture();
        if (copies == null || copies.encoder != device.createCommandEncoder() || copies.rgb != rgb || copies.z != raw) {
            retire();
            try {
                copies = record(device, rgb, raw, w, h);
            } catch (RuntimeException | LinkageError e) {
                recordFailed = true;
                Config.LOG.warn("Using normal SGVK opaque copies after command recording failed", e);
                return false;
            }
        }
        copies.encoder.execute(copies.cmd);
        return true;
    }

    // RenderPearl accepts primary buffers directly in its graphics submission.
    // Its transient pools reset every two submits, so this immutable recording
    // needs its own pool. Only the render thread touches it on the host.
    private record Copies(VulkanCommandEncoder encoder, VulkanGpuTexture rgb, VulkanGpuTexture z,
                          long pool, VkCommandBuffer cmd) {
        void destroy() { vkDestroyCommandPool(cmd.getDevice(), pool, null); }
    }

    private Copies record(VulkanDevice device, VulkanGpuTexture rgb, VulkanGpuTexture z, int w, int h) {
        var d = device.vkDevice();
        try (var stack = MemoryStack.stackPush()) {
            var out = stack.mallocLong(1);
            Gpu.check(vkCreateCommandPool(d, VkCommandPoolCreateInfo.calloc(stack).sType$Default()
                    .queueFamilyIndex(device.graphicsQueue().queueFamilyIndex()), null, out), "SGVK copy pool");
            long pool = out.get(0);
            try {
                var address = stack.mallocPointer(1);
                Gpu.check(vkAllocateCommandBuffers(d, VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
                        .commandPool(pool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1), address),
                        "SGVK copy commands");
                var cmd = new VkCommandBuffer(address.get(0), d);
                Gpu.check(vkBeginCommandBuffer(cmd, VkCommandBufferBeginInfo.calloc(stack).sType$Default()
                        .flags(VK_COMMAND_BUFFER_USAGE_SIMULTANEOUS_USE_BIT)), "begin SGVK copies");
                var region = VkImageCopy.calloc(1, stack);
                region.extent().set(w, h, 1);
                copy(cmd, region, rgb, color.texture(), VK_IMAGE_ASPECT_COLOR_BIT, stack);
                copy(cmd, region, z, depth.texture(), VK_IMAGE_ASPECT_DEPTH_BIT, stack);
                Gpu.check(vkEndCommandBuffer(cmd), "end SGVK copies");
                return new Copies(device.createCommandEncoder(), rgb, z, pool, cmd);
            } catch (RuntimeException | Error e) {
                vkDestroyCommandPool(d, pool, null);
                throw e;
            }
        }
    }

    // Match both GENERAL-layout copies and both of RenderPearl's barriers.
    private static void copy(VkCommandBuffer cmd, VkImageCopy.Buffer region, VulkanGpuTexture src,
                             VulkanGpuTexture dst, int aspect, MemoryStack stack) {
        region.srcSubresource().aspectMask(aspect).layerCount(1);
        region.dstSubresource().set(region.srcSubresource());
        vkCmdCopyImage(cmd, src.vkImage(), VK_IMAGE_LAYOUT_GENERAL, dst.vkImage(), VK_IMAGE_LAYOUT_GENERAL, region);
        VulkanCommandEncoder.memoryBarrier(cmd, stack);
    }

    private void retire() {
        if (copies != null) {
            copies.encoder.queueForDestroy(copies::destroy);
            copies = null;
        }
    }

    private static void release(VulkanGpuTextureView view) {
        if (view == null) return;
        var texture = view.texture();
        view.close();
        texture.close();
    }

    @Override public void close() {
        ready = false;
        retire();
        release(color);
        release(depth);
        color = depth = null;
        owner = null;
    }
}
