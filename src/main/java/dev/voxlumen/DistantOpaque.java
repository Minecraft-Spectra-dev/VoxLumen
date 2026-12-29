package dev.voxlumen;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;

/** Retain the opaque surface before a provider reuses both attachments for water. */
public final class DistantOpaque implements AutoCloseable {
    private VulkanGpuTextureView color, depth;
    private boolean ready, warned;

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
        ready = false;
        if (!usable(source, GpuFormat.RGBA8_UNORM) || !usable(z, GpuFormat.D32_FLOAT)) return false;
        int w = source.getWidth(0), h = source.getHeight(0);
        if (w != z.getWidth(0) || h != z.getHeight(0)) return false;
        try {
            if (color == null || depth == null || color.getWidth(0) != w || color.getHeight(0) != h) {
                close();
                color = allocate("VoxLumen LOD bed", GpuFormat.RGBA8_UNORM, w, h);
                depth = allocate("VoxLumen LOD bed depth", GpuFormat.D32_FLOAT, w, h);
            }
            var encoder = RenderSystem.getDevice().createCommandEncoder();
            encoder.copyTextureToTexture(source.texture(), color.texture(), 0, 0, 0, 0, 0, w, h);
            encoder.copyTextureToTexture(z.texture(), depth.texture(), 0, 0, 0, 0, 0, w, h);
            ready = true;
        } catch (RuntimeException | LinkageError e) {
            if (!warned) Config.LOG.warn("Could not capture the opaque LOD surface", e);
            warned = true;
            close();
        }
        return ready;
    }

    private static void release(VulkanGpuTextureView view) {
        if (view == null) return;
        var texture = view.texture();
        view.close();
        texture.close();
    }

    @Override public void close() {
        ready = false;
        release(color);
        release(depth);
        color = depth = null;
    }
}
