package dev.voxlumen;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.joml.Matrix4fStack;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.function.Supplier;

/** SGVK normally draws into the main target during LevelRenderer's opaque pass. */
public final class SeedGenVulkanite implements AutoCloseable {
    private static final float FAR_DEPTH = 0f; // Minecraft's reversed Z clear value
    private static final ThreadLocal<Depth> ACTIVE = new ThreadLocal<>();
    record Depth(GpuTextureView target, GpuTextureView empty) {}

    private final Api api = bind();
    private final DistantOpaque opaque = new DistantOpaque();
    private final DistantHeights heights = new DistantHeights();
    private final SgHeightTiles tiles = new SgHeightTiles(heights);
    private GpuTextureView emptyDepth;
    private boolean warned, fallback;
    private int reported;

    void writeTerrain(Frame frame, VkCommandBuffer cmd, int chunks) {
        var header = frame.sceneUpload.mapped;
        header.putFloat(Frame.CURVE, api.radius()).putFloat(Frame.CURVE + 4, 16f * chunks)
                .putFloat(Frame.CURVE + 8, api.shiftX).putFloat(Frame.CURVE + 12, api.shiftZ);
        heights.write(frame, cmd);
    }

    private static Api bind() {
        if (!RendererPlugin.SODIUM_ACTIVE || !FabricLoader.getInstance().isModLoaded("sgvulkanite")) return null;
        try {
            return new Api(Class.forName("mobius.sgvulkanite.SGVulkanite", false, SeedGenVulkanite.class.getClassLoader()));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Config.LOG.warn("SeedGen Vulkanite rendering API unavailable", e);
            return null;
        }
    }

    DistantTerrain.Layer render(Minecraft game, GpuBufferSlice fog) {
        if (api == null || game.level == null) return null;
        try {
            var target = game.gameRenderer.mainRenderTarget();
            if (!(target.getColorTextureView() instanceof VulkanGpuTextureView color)
                    || !(target.getDepthTextureView() instanceof VulkanGpuTextureView depth)
                    || !usable(color, GpuFormat.RGBA8_UNORM) || !usable(depth, GpuFormat.D32_FLOAT)
                    || color.getWidth(0) != depth.getWidth(0) || color.getHeight(0) != depth.getHeight(0))
                return null;
            var state = game.gameRenderer.gameRenderState().levelRenderState;
            try (var layer = SgMaterials.begin(color, depth, opaque, !fallback)) {
                tiles.begin(game.level);
                try {
                    if (!api.draw(state, fog, RenderSystem.getModelViewStack(), () -> prepare(color, depth))) return null;
                } finally {
                    tiles.end();
                }
                // A failure in a later pass can leave two encodings in the
                // same target. Never interpret those mixed bytes as material.
                if (layer.failed()) {
                    fallback = true;
                    if (layer.materials()) return null;
                }
                int mode = layer.materials() ? DistantTerrain.SG_MATERIALS
                        : layer.used() ? DistantTerrain.SG_TRANSLUCENT : DistantTerrain.SG_COLOR;
                var base = layer.materials() ? layer.opaqueColor() : null;
                var z = layer.materials() ? layer.opaqueDepth() : null;
                int status = mode | (base == null ? 0 : 8);
                if (reported != status) {
                    reported = status;
                    Config.LOG.info("SeedGen Vulkanite | {}x{} LOD textures | {} | opaque layer {}",
                            color.getWidth(0), color.getHeight(0), layer.materials() ? "materials"
                                    : layer.used() ? "translucent depth" : "opaque depth",
                            base == null ? "unavailable" : base.getWidth(0) + "x" + base.getHeight(0));
                }
                return new DistantTerrain.Layer(color, depth, FAR_DEPTH, api.m22, api.m32, mode, base, z);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            if (!warned) Config.LOG.warn("Could not render SeedGen Vulkanite terrain", e);
            warned = true;
            return null;
        }
    }

    // No vanilla terrain has rendered yet. The incoming scene depth is uniformly
    // far, even when SGVK's half-resolution composite writes to the main depth.
    private Depth prepare(GpuTextureView color, GpuTextureView depth) {
        var device = RenderSystem.getDevice();
        var encoder = device.createCommandEncoder();
        int w = depth.getWidth(0), h = depth.getHeight(0);
        if (emptyDepth == null || emptyDepth.getWidth(0) != w || emptyDepth.getHeight(0) != h) {
            releaseDepth();
            var texture = device.createTexture("VoxLumen SGVK scene depth",
                    GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_DST,
                    GpuFormat.D32_FLOAT, w, h, 1, 1);
            try {
                encoder.clearDepthTexture(texture, FAR_DEPTH);
                emptyDepth = device.createTextureView(texture);
            } catch (RuntimeException | Error e) {
                texture.close();
                throw e;
            }
        }
        encoder.clearColorAndDepthTextures(color.texture(), new Vector4f(0, 0, 0, 1), depth.texture(), FAR_DEPTH);
        return new Depth(depth, emptyDepth);
    }

    public static GpuTextureView sampledDepth(String pipeline, String uniform, GpuTextureView view,
                                              List<GpuTextureView> attachments) {
        if (!SgMaterials.composite(pipeline)) return view;
        var active = ACTIVE.get();
        if (active == null || !attachments.contains(active.target)) return view;
        if ("MainDepth".equals(uniform) && view == active.target) return active.empty;
        SgMaterials.sampled(uniform, view);
        return view;
    }

    @Override
    public void close() {
        tiles.close();
        heights.close();
        opaque.close();
        releaseDepth();
    }

    private void releaseDepth() {
        if (emptyDepth == null) return;
        var texture = emptyDepth.texture();
        emptyDepth.close();
        emptyDepth = null;
        texture.close();
    }

    static boolean usable(VulkanGpuTextureView view, GpuFormat format) {
        if (view.isClosed() || view.vkImageView() == 0) return false;
        var texture = view.texture();
        return !texture.isClosed() && texture.getFormat() == format
                && (texture.usage() & GpuTexture.USAGE_TEXTURE_BINDING) != 0;
    }

    static final class Api {
        private final Method enter, exit, otherLevel, active, draw, projection;
        private float m22, m32;
        private final Integer radiusOverride = Integer.getInteger("sgvulkanite.curvature");
        private Method config;
        private Field curvature, camera;
        private Method detached, anchorX, anchorZ;
        private float shiftX, shiftZ;

        // SGVK can keep the curvature centred on the player when the camera detaches.
        // Vertical translation cancels against the sea level in the inverse transform.
        private void cameraShift(LevelRenderState state) {
            shiftX = shiftZ = 0;
            if (camera == null) return;
            try {
                Object frame = camera.get(null);
                if (frame != null && (boolean) detached.invoke(frame)) {
                    var eye = state.cameraRenderState.pos;
                    shiftX = (float) (eye.x - (double) anchorX.invoke(frame));
                    shiftZ = (float) (eye.z - (double) anchorZ.invoke(frame));
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                camera = null;
                shiftX = shiftZ = 0;
            }
        }

        private static float radius(int km) {
            return km == 0 ? 0 : .5f / (1f / (2000f * km));
        }

        // Match the signed sphere used by SGVK. Older builds may only expose the draw API.
        float radius() {
            if (radiusOverride != null) return radius(radiusOverride);
            if (curvature == null) return 0;
            try {
                return radius(curvature.getInt(config.invoke(null)));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                curvature = null;
                return 0;
            }
        }

        Api(Class<?> host) throws NoSuchMethodException {
            try {
                config = host.getMethod("config");
                curvature = config.getReturnType().getField("curvature");
            } catch (NoSuchMethodException | NoSuchFieldException ignored) {}
            try {
                var current = Class.forName("mobius.sgvulkanite.p450d8cfc.CeyFBQncCm", false,
                        host.getClassLoader()).getField("current");
                detached = current.getType().getMethod("detached");
                anchorX = current.getType().getMethod("x");
                anchorZ = current.getType().getMethod("z");
                camera = current;
            } catch (ReflectiveOperationException | LinkageError ignored) {}
            projection = host.getMethod("renderProjection");
            enter = host.getMethod("viewIn");
            exit = host.getMethod("viewOut");
            otherLevel = host.getMethod("otherLevel");
            active = host.getMethod("drawsLods");
            draw = host.getMethod("drawLods", LevelRenderState.class, GpuBufferSlice.class);
        }

        boolean draw(LevelRenderState state, GpuBufferSlice fog, Matrix4fStack stack, Supplier<Depth> prepare)
                throws ReflectiveOperationException {
            enter.invoke(null);
            try {
                if ((boolean) otherLevel.invoke(null)) return false;
                boolean drawing = (boolean) active.invoke(null);
                var oldFog = RenderSystem.getShaderFog();
                stack.pushMatrix();
                try {
                    stack.mul(state.cameraRenderState.viewRotationMatrix);
                    if (drawing) ACTIVE.set(prepare.get());
                    // SGVK also services its session and releases views while paused.
                    draw.invoke(null, state, fog);
                    if (drawing) {
                        cameraShift(state);
                        Matrix4fc matrix = (Matrix4fc) projection.invoke(null);
                        if (matrix == null || matrix.m23() != -1 || matrix.m33() != 0 || !(matrix.m32() > 0)
                                || matrix.m22() < 0 || !Float.isFinite(matrix.m22() + matrix.m32()))
                            matrix = state.cameraRenderState.projectionMatrix;
                        m22 = matrix.m22();
                        m32 = matrix.m32();
                    }
                    return drawing;
                } finally {
                    if (drawing) ACTIVE.remove();
                    stack.popMatrix();
                    RenderSystem.setShaderFog(oldFog);
                }
            } finally {
                exit.invoke(null);
            }
        }
    }
}
