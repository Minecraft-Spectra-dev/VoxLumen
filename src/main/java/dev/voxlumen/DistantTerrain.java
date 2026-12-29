package dev.voxlumen;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;

/** Borrow the provider's visible and opaque terrain layers for this frame. */
public final class DistantTerrain implements AutoCloseable {
    public static final boolean INSTALLED = FabricLoader.getInstance().isModLoaded("sgvulkanite")
            || FabricLoader.getInstance().isModLoaded("distanthorizons");
    static final int ENABLED = 1 << 15, FORWARD_Z = 1 << 16, OPAQUE = 1 << 17, RAY_MESH = 1 << 18;
    static final int DH_MATERIALS = 1, SG_COLOR = 2, SG_TRANSLUCENT = 3, SG_MATERIALS = 4;
    private static final int COLOR = Dynamic.TEXTURES - 2, DEPTH = Dynamic.TEXTURES - 1;
    private final SeedGenVulkanite vulkanite = new SeedGenVulkanite();
    private final DistantHorizons horizons = new DistantHorizons();

    record Layer(VulkanGpuTextureView color, VulkanGpuTextureView depth, float farDepth,
                 float m22, float m32, int mode, VulkanGpuTextureView opaqueColor, VulkanGpuTextureView opaqueDepth) {
        Layer(VulkanGpuTextureView color, VulkanGpuTextureView depth, float farDepth, float m22, float m32, int mode) {
            this(color, depth, farDepth, m22, m32, mode, null, null);
        }
        boolean hasOpaque() { return opaqueColor != null && opaqueDepth != null; }
        Layer(VulkanGpuTextureView color, VulkanGpuTextureView depth, float farDepth) {
            this(color, depth, farDepth, 0, 0, 0);
        }
        int bind(long[] views) {
            views[COLOR] = color.vkImageView();
            views[DEPTH] = depth.vkImageView();
            if (!hasOpaque()) return COLOR;
            views[COLOR - 2] = opaqueColor.vkImageView();
            views[DEPTH - 2] = opaqueDepth.vkImageView();
            return COLOR - 2;
        }
        void write(ByteBuffer header, int seaLevel) {
            int flags = ENABLED | (farDepth > .5f ? FORWARD_Z : 0) | (hasOpaque() ? OPAQUE : 0);
            header.putInt(Frame.EFFECTS, header.getInt(Frame.EFFECTS) | flags);
            header.putFloat(Frame.DISTANT, m22).putFloat(Frame.DISTANT + 4, m32)
                    .putFloat(Frame.DISTANT + 8, seaLevel).putInt(Frame.DISTANT + 12, mode);
        }
        int width() { return color.getWidth(0); }
        int height() { return color.getHeight(0); }
    }

    // While terrain is loaded in horizontal chunks, the tracer uses a spherical limit.
    // Cover the corners of the hand-off at altitude without scaling the TLAS to orbital views.
    static float nearRange(float horizontal, double altitude) {
        // Include the shore below sea level. Keep two sections of overlap
        // while the provider is still clipping against the vanilla columns.
        float rise = Math.clamp((float) altitude + 8, 0, horizontal + 32);
        float radius = (float) Math.hypot(horizontal, rise);
        return Math.max(horizontal, radius - Math.max(0, (float) altitude - radius));
    }

    Layer collect(Minecraft game, GpuBufferSlice fog) {
        if (!INSTALLED) return null;
        var previous = RenderSystem.getShaderFog();
        try {
            RenderSystem.setShaderFog(fog);
            var layer = vulkanite.render(game, fog);
            if (layer == null) return horizons.render(game);
            horizons.idle();
            return layer;
        } finally {
            RenderSystem.setShaderFog(previous);
        }
    }

    void write(Minecraft game, Layer layer, Frame frame, VkCommandBuffer cmd) {
        layer.write(frame.sceneUpload.mapped, game.level.getSeaLevel());
        if (layer.mode == SG_MATERIALS) vulkanite.writeTerrain(frame, cmd, game.options.getEffectiveRenderDistance());
        if (layer.mode == DH_MATERIALS) horizons.heights().write(frame, cmd);
    }

    @Override public void close() {
        try { vulkanite.close(); }
        finally { horizons.close(); }
    }
}
