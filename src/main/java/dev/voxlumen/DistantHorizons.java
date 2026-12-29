package dev.voxlumen;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.voxlumen.DistantTerrain.Layer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.world.level.dimension.DimensionType.Skybox;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** The vanilla translucent pass normally drives DH. Borrow its output for this frame only. */
final class DistantHorizons implements AutoCloseable {
    private final Api api = bind();
    private boolean warned;
    private int reported;

    @Override public void close() {
        if (api != null) {
            api.tiles.close();
            api.heights.close();
            api.opaque.close();
        }
    }

    DistantHeights heights() { return api.heights; }

    // SGVK can take over for a few frames. Consume any already-started DH work
    // without drawing or re-registering a builder for an inactive world.
    void idle() {
        if (api == null || !api.tiles.watching()) return;
        try {
            api.tiles.idle(api.clientLevel(api.renderProxy.get(null)));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            api.tiles.close();
            if (!warned) Config.LOG.warn("Could not check Distant Horizons level", e);
            warned = true;
        }
    }

    static Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName("com.seibel.distanthorizons." + name, false, DistantHorizons.class.getClassLoader());
    }

    private static Api bind() {
        if (!FabricLoader.getInstance().isModLoaded("distanthorizons")) return null;
        try {
            var graphics = type("core.config.Config$Client$Advanced$Graphics");
            return new Api(type("api.DhApi$Delayed"), type("api.objects.math.DhApiMat4f"),
                    type("api.interfaces.render.IDhApiBlazeTextureWrapper"),
                    type("common.render.blaze.apply.BlazeDhMcCompositeRenderer"),
                    graphics, type("core.config.Config$Client$Advanced$Graphics$GenericRendering"), DhMaterials.bind(graphics));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Config.LOG.warn("Distant Horizons rendering API unavailable", e);
            return null;
        }
    }

    Layer render(Minecraft minecraft, Matrix4f raster) {
        if (api == null || minecraft.level == null) return null;
        try {
            var state = minecraft.gameRenderer.gameRenderState().levelRenderState;
            var layer = api.render(state.cameraRenderState, raster, state.skyRenderState, RenderSystem.getModelViewStack(),
                    minecraft.getDeltaTracker().getRealtimeDeltaTicks());
            if (layer == null) return null;
            int mode = layer.mode() != DistantTerrain.DH_MATERIALS ? 1 : layer.hasOpaque() ? 3 : 2;
            if (mode > reported) {
                reported = mode;
                Config.LOG.info("Distant Horizons | {}x{} LOD textures | {}", layer.width(), layer.height(),
                        mode == 1 ? "DH color" : mode == 2 ? "VoxLumen materials" : "VoxLumen materials + opaque layer");
            }
            return layer;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            if (!warned) Config.LOG.warn("Could not render Distant Horizons terrain", e);
            warned = true;
            return null;
        }
    }

    static final class Api {
        private final Field worldProxy, renderProxy, instance, pending, success, payload, farDepth;
        private final Method loaded, level, injections, deferred, pass, clear, color, depth, unwrap, direction;
        private final Field clouds, changeVanillaSettings;
        private final Method hasOverride, get, setOverride;
        private final Constructor<?> matrix;
        private final DhMaterials materials;
        private final DistantHeights heights = new DistantHeights();
        private final DhHeightTiles tiles = new DhHeightTiles(heights);
        private final DistantOpaque opaque = new DistantOpaque();
        private final Runnable saveOpaque = this::captureOpaque;
        private boolean captureWarned;
        private final Matrix4f transpose = new Matrix4f();
        private final float[] rows = new float[16];

        Api(Class<?> delayed, Class<?> mat, Class<?> texture, Class<?> composite, Class<?> graphics, Class<?> generic,
            DhMaterials materials) throws ReflectiveOperationException {
            this.materials = materials;
            worldProxy = delayed.getField("worldProxy");
            renderProxy = delayed.getField("renderProxy");
            loaded = worldProxy.getType().getMethod("worldLoaded");
            level = worldProxy.getType().getMethod("getSinglePlayerLevel");
            var renderer = renderProxy.getType();
            injections = renderer.getMethod("getUseDhRenderInjections");
            deferred = renderer.getMethod("getDeferTransparentRendering");
            matrix = mat.getConstructor(float[].class);
            pass = renderer.getMethod("renderLodPass", mat, mat, float.class, level.getReturnType(), boolean.class);
            color = renderer.getMethod("getDhColorTextureBlazeWrapper");
            depth = renderer.getMethod("getDhDepthTextureBlazeWrapper");
            success = color.getReturnType().getField("success");
            payload = color.getReturnType().getField("payload");
            unwrap = texture.getMethod("getWrappedMcObject");
            direction = renderer.getMethod("getDepthDirection");
            farDepth = direction.getReturnType().getField("farDepth");
            // DH 3.5 retains both textures across frames, including when drawing was skipped.
            instance = composite.getField("INSTANCE");
            clear = composite.getMethod("clearPending");
            pending = composite.getDeclaredField("compositePending");
            pending.setAccessible(true);
            clouds = generic.getField("enableCloudRendering");
            changeVanillaSettings = graphics.getField("overrideVanillaGraphicsSettings");
            var entry = clouds.getType();
            hasOverride = entry.getMethod("mcVersionOverridePresent");
            get = entry.getMethod("get");
            setOverride = entry.getMethod("setMcVersionOverrideValue", Object.class);
        }

        // DH's compatibility override is memory-only. Its regular API setter also fires change
        // listeners and locks the option in the menu for 500 ms after the override is cleared.
        private record Restore(Object entry, Method setter, Object previous) implements AutoCloseable {
            @Override public void close() throws ReflectiveOperationException {
                setter.invoke(entry, previous);
            }
        }

        private Restore disable(Field option) throws ReflectiveOperationException {
            Object entry = option.get(null);
            Object previous = (boolean) hasOverride.invoke(entry) ? get.invoke(entry) : null;
            if (Boolean.FALSE.equals(previous)) return null;
            setOverride.invoke(entry, false);
            return new Restore(entry, setOverride, previous);
        }

        private Object clientLevel(Object renderer) throws ReflectiveOperationException {
            Object world = worldProxy.get(null);
            if (world == null || renderer == null || !(boolean) loaded.invoke(world)
                    || !(boolean) injections.invoke(renderer)) return null;
            // In the client API this returns the current client level, including on multiplayer servers.
            return level.invoke(world);
        }

        Layer render(CameraRenderState camera, Matrix4f raster, SkyRenderState sky, Matrix4fStack stack, float ticks)
                throws ReflectiveOperationException {
            opaque.reset();
            Object renderer = renderProxy.get(null);
            Object wrapper = clientLevel(renderer);
            tiles.begin(wrapper);
            if (wrapper == null) return null;
            Object composite = instance.get(null);
            clear.invoke(composite);
            var skybox = sky.skybox;
            stack.pushMatrix();
            try {
                // The skipped vanilla pass never creates SkyRenderer. VoxLumen supplies its own sky.
                sky.skybox = Skybox.NONE;
                stack.mul(camera.viewRotationMatrix);
                // DhApiMat4f copies rows, whereas JOML's default export is column-major.
                Object view = matrix.newInstance(stack.transpose(transpose).get(rows));
                Object projection = matrix.newInstance(raster.transpose(transpose).get(rows));
                // DH normally adds its own cloud layer and changes vanilla clouds and chunk fade on first draw.
                try (var cloudState = disable(clouds); var vanillaState = disable(changeVanillaSettings);
                     var frame = materials == null ? null : materials.begin(wrapper, saveOpaque);
                     var ssao = frame == null ? null : disable(frame.ssao);
                     var aa = frame == null ? null : disable(frame.antialiasing)) {
                    pass.invoke(renderer, view, projection, ticks, wrapper, false);
                    if ((boolean) deferred.invoke(renderer)) pass.invoke(renderer, view, projection, ticks, wrapper, true);
                }
                if (!pending.getBoolean(composite) || (materials != null && !materials.valid())) return null;
                var rgb = texture(color.invoke(renderer), GpuFormat.RGBA8_UNORM);
                var z = texture(depth.invoke(renderer), GpuFormat.D32_FLOAT);
                if (rgb == null || z == null || rgb.getWidth(0) != z.getWidth(0) || rgb.getHeight(0) != z.getHeight(0))
                    return null;
                float far = farDepth.getFloat(direction.invoke(renderer));
                if (materials == null || !materials.used()) return new Layer(rgb, z, far);
                return new Layer(rgb, z, far, materials.m22, materials.m32, DistantTerrain.DH_MATERIALS,
                        opaque.color(), opaque.depth());
            } finally {
                sky.skybox = skybox;
                stack.popMatrix();
                clear.invoke(composite);
                tiles.flush();
            }
        }

        // The transparent draw writes the nearest surface into the same attachments.
        // Keep the unlit bed on the device before water replaces it.
        private void captureOpaque() {
            if (!materials.used()) return;
            try {
                Object renderer = renderProxy.get(null);
                var rgb = texture(color.invoke(renderer), GpuFormat.RGBA8_UNORM);
                var z = texture(depth.invoke(renderer), GpuFormat.D32_FLOAT);
                if (rgb != null && z != null) opaque.capture(rgb, z);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                opaque.reset();
                if (!captureWarned) Config.LOG.warn("Distant Horizons opaque layer unavailable", e);
                captureWarned = true;
            }
        }

        private VulkanGpuTextureView texture(Object result, GpuFormat format) throws ReflectiveOperationException {
            if (result == null || !success.getBoolean(result)) return null;
            Object wrapped = payload.get(result);
            // DH's Blaze wrapper exposes the texture, its view and its sampler in that order.
            if (wrapped == null || !(unwrap.invoke(wrapped) instanceof Object[] parts) || parts.length < 2
                    || !(parts[1] instanceof VulkanGpuTextureView view) || view.isClosed() || view.vkImageView() == 0)
                return null;
            var texture = view.texture();
            return !texture.isClosed() && texture.getFormat() == format
                    && (texture.usage() & GpuTexture.USAGE_TEXTURE_BINDING) != 0 ? view : null;
        }
    }
}
