package dev.voxlumen;

import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.world.level.dimension.DimensionType.Skybox;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;

import java.lang.reflect.InvocationTargetException;

/** Exercise the optional pass without loading DH or creating a GPU device. */
final class DistantHorizonsChecks {
    private enum Face { DOWN, UP, NORTH, SOUTH, WEST, EAST }
    private enum Pass { OPAQUE, OPAQUE_WITHOUT_SSAO, TRANSPARENT }
    public record Matrix(float[] rows) {
        public Matrix { rows = rows.clone(); }
    }

    static final class Option {
        Boolean override;
        public boolean mcVersionOverridePresent() { return override != null; }
        public Boolean get() { return override == null ? Boolean.TRUE : override; }
        public void setMcVersionOverrideValue(Object value) { override = (Boolean) value; }
    }

    static final class Fake {
        public static final Fake INSTANCE = new Fake();
        public static Fake worldProxy, renderProxy;
        public static final Option enableCloudRendering = new Option(), overrideVanillaGraphicsSettings = new Option();
        public static final Option enableSsao = new Option(), enableAntiAliasing = new Option();
        public final Fake dhProjectionMatrix = this;
        public float m22 = 1f/255f, m23 = 256f/255f;
        public boolean success = true;
        public Object payload = this;
        public float farDepth;
        private boolean compositePending, draw, fail, deferred;
        private int passes, reads;
        private final SkyRenderState sky = new SkyRenderState();

        public boolean worldLoaded() { return true; }
        public int getMinHeight() { return -64; }
        public Fake getSinglePlayerLevel() { return this; }
        public boolean getUseDhRenderInjections() { return true; }
        public boolean getDeferTransparentRendering() { return deferred; }
        public float getShade(Face face) { return face == Face.UP ? 1f : .8f; }
        public Object getRenderPass() { return null; }
        public void clearPending() { compositePending = false; }
        public void renderLodPass(Matrix view, Matrix projection, float ticks, Fake level, boolean transparent) {
            if (enableCloudRendering.get() || overrideVanillaGraphicsSettings.get())
                throw new AssertionError("DH drawing clouds or changing vanilla graphics settings");
            if (enableSsao.get() || enableAntiAliasing.get() || DhMaterials.skipFog())
                throw new AssertionError("DH material preprocessing or fog disabled before capturing materials");
            if (sky.skybox != Skybox.NONE || level != this || ticks != .5f || view.rows[3] != 2f
                    || projection.rows[2] != -.001f || projection.rows[6] != .002f
                    || projection.rows[11] != .05f || projection.rows[14] != -1f)
                throw new AssertionError("DH camera conversion");
            passes += transparent ? 10 : 1;
            if (draw) compositePending = true;
            if (fail) throw new IllegalStateException("simulated failure");
        }
        public Fake getDhColorTextureBlazeWrapper() { reads++; return this; }
        public Fake getDhDepthTextureBlazeWrapper() { reads++; return this; }
        public Object getWrappedMcObject() { return new Object[]{null, null, null}; }
        public Fake getDepthDirection() { return this; }
    }

    static void run() throws ReflectiveOperationException {
        var materials = new DhMaterials(Fake.class, Fake.class, Fake.class, Fake.class, Face.class);
        var api = new DistantHorizons.Api(Fake.class, Matrix.class, Fake.class, Fake.class, Fake.class, Fake.class, materials);
        var camera = new CameraRenderState();
        camera.viewRotationMatrix.translation(2f, 0f, 0f);
        camera.projectionMatrix.m23(-1f).m32(.05f);
        var raster = new Matrix4f(camera.projectionMatrix).m20(-.001f).m21(.002f);
        var stack = new Matrix4fStack(2);
        var dh = Fake.INSTANCE;
        int[] saves = {0};
        try (var ignored = materials.begin(dh, () -> saves[0]++)) {
            DhMaterials.beforePass(Pass.OPAQUE);
            DhMaterials.beforePass(Pass.OPAQUE_WITHOUT_SSAO);
            if (saves[0] != 0) throw new AssertionError("Incomplete DH bed");
            DhMaterials.beforePass(Pass.TRANSPARENT);
            DhMaterials.beforePass(Pass.TRANSPARENT);
            if (saves[0] != 1) throw new AssertionError("DH bed must be saved once before transparent surfaces");
        }
        try (var ignored = materials.begin(dh, () -> saves[0]++)) {
            DhMaterials.beforePass(Pass.OPAQUE);
        }
        DhMaterials.beforePass(Pass.TRANSPARENT);
        if (saves[0] != 1) throw new AssertionError("DH bed capture escaped its frame");
        materials.readProjection(dh);
        if (Math.abs(materials.m32 / (.5f + materials.m22) - 512f/257f) > 1e-5f)
            throw new AssertionError("DH reversed depth conversion");
        dh.sky.skybox = Skybox.OVERWORLD;
        if (api.render(camera, raster, dh.sky, stack, .5f) != null) throw new AssertionError("DH still initializing");
        Fake.renderProxy = Fake.worldProxy = dh;
        dh.compositePending = true;
        if (api.render(camera, raster, dh.sky, stack, .5f) != null || dh.passes != 1 || dh.reads != 0)
            throw new AssertionError("Stale DH textures");
        if (Fake.enableCloudRendering.mcVersionOverridePresent() || Fake.overrideVanillaGraphicsSettings.mcVersionOverridePresent())
            throw new AssertionError("DH settings override remained after a skipped frame");
        dh.deferred = dh.draw = true;
        Fake.enableCloudRendering.override = true;
        Fake.overrideVanillaGraphicsSettings.override = false;
        if (api.render(camera, raster, dh.sky, stack, .5f) != null || dh.passes != 12 || dh.reads != 2)
            throw new AssertionError("DH deferred pass or invalid texture view");
        if (!Boolean.TRUE.equals(Fake.enableCloudRendering.override) || !Boolean.FALSE.equals(Fake.overrideVanillaGraphicsSettings.override))
            throw new AssertionError("Existing DH compatibility flags were changed");
        Fake.overrideVanillaGraphicsSettings.override = null;
        dh.fail = true;
        try {
            api.render(camera, raster, dh.sky, stack, .5f);
            throw new AssertionError("Missing DH failure");
        } catch (InvocationTargetException expected) {
            if (!(expected.getCause() instanceof IllegalStateException)) throw expected;
        }
        if (dh.compositePending || dh.sky.skybox != Skybox.OVERWORLD || stack.m30() != 0f
                || camera.projectionMatrix.m20() != 0 || camera.projectionMatrix.m21() != 0
                || Fake.enableSsao.mcVersionOverridePresent() || Fake.enableAntiAliasing.mcVersionOverridePresent()
                || DhMaterials.skipFog() || materials.m22 != 0 || materials.m32 != 0
                || !Boolean.TRUE.equals(Fake.enableCloudRendering.override) || Fake.overrideVanillaGraphicsSettings.mcVersionOverridePresent())
            throw new AssertionError("DH leaked render state");
        Fake.renderProxy = Fake.worldProxy = null;
        if (api.render(camera, raster, dh.sky, stack, .5f) != null || dh.compositePending)
            throw new AssertionError("DH render after disconnect");
    }
}
