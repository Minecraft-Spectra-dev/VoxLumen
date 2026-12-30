package dev.voxlumen;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import java.util.ArrayList;
import java.util.Arrays;

/** Snapshot animated atlases (including their mip chains) on the graphics queue. */
final class OfflineTextures implements AutoCloseable {
    private final ArrayList<VulkanGpuTextureView> owned = new ArrayList<>();
    private final ArrayList<VulkanGpuTextureView> borrowed = new ArrayList<>();
    final long[] views = new long[Dynamic.TEXTURES];

    void capture(Dynamic dynamic, DistantTerrain.Layer layer) {
        // Slot zero is the block atlas and also fills unused descriptors.
        Arrays.fill(views, freeze(dynamic.source(0)));
        for (int slot : dynamic.textureSlots().values())
            if (slot != 0) views[slot] = freeze(dynamic.source(slot));
        // LOD providers are idle during replay. Their last attachments are already stationary.
        if (layer != null) {
            layer.bind(views);
            borrowed.add(layer.color());
            borrowed.add(layer.depth());
            if (layer.hasOpaque()) {
                borrowed.add(layer.opaqueColor());
                borrowed.add(layer.opaqueDepth());
            }
        }
    }

    private long freeze(VulkanGpuTextureView source) {
        var original = source.texture();
        if ((original.usage() & GpuTexture.USAGE_COPY_SRC) == 0) {
            // Some standalone skins are sample-only. Never issue an illegal image copy.
            borrowed.add(source);
            return source.vkImageView();
        }
        var device = RenderSystem.getDevice();
        var copy = device.createTexture("VoxLumen offline texture",
                GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST, original.getFormat(),
                original.getWidth(0), original.getHeight(0), 1, original.getMipLevels());
        VulkanGpuTextureView view;
        try {
            view = (VulkanGpuTextureView) device.createTextureView(copy, source.baseMipLevel(), source.mipLevels());
        } catch (RuntimeException | Error e) {
            copy.close();
            throw e;
        }
        owned.add(view);
        var encoder = device.createCommandEncoder();
        for (int mip = source.baseMipLevel(); mip < source.baseMipLevel() + source.mipLevels(); mip++)
            encoder.copyTextureToTexture(original, copy, mip, 0, 0, 0, 0, original.getWidth(mip), original.getHeight(mip));
        return view.vkImageView();
    }

    boolean valid() {
        for (var view : borrowed) if (view.isClosed() || view.texture().isClosed()) return false;
        return true;
    }

    @Override public void close() {
        for (var view : owned) {
            var texture = view.texture();
            view.close();
            texture.close();
        }
        owned.clear();
        borrowed.clear();
    }
}
