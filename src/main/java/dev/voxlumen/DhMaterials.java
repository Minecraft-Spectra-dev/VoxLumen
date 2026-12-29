package dev.voxlumen;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/** Select our terrain shader only while VoxLumen requests a DH layer on this thread. */
public final class DhMaterials implements AutoCloseable {
    public interface FogControl {}
    public interface TerrainControl {}

    private static final ThreadLocal<DhMaterials> CURRENT = new ThreadLocal<>();
    private final Field projection, scale, offset;
    private final Method renderPass, shade;
    private final Object[] faces;
    private final float[] shading = new float[6];
    final Field ssao, antialiasing;
    private RenderPipeline pipeline;
    private Runnable saveOpaque;
    private boolean failed, used;
    float m22, m32;

    static DhMaterials bind(Class<?> graphics) {
        try {
            String blaze = "common.render.blaze.";
            var fog = DistantHorizons.type(blaze + "postProcessing.BlazeDhFogRenderer");
            var terrain = DistantHorizons.type(blaze + "BlazeDhTerrainRenderer");
            if (!FogControl.class.isAssignableFrom(fog) || !TerrainControl.class.isAssignableFrom(terrain)) return null;
            return new DhMaterials(graphics,
                    DistantHorizons.type("api.methods.events.sharedParameterObjects.DhApiRenderParam"),
                    DistantHorizons.type(blaze + "wrappers.RenderPassWrapper"),
                    DistantHorizons.type("core.wrapperInterfaces.world.IClientLevelWrapper"),
                    DistantHorizons.type("core.enums.EDhDirection"));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Config.LOG.warn("Using the standard Distant Horizons terrain shader", e);
            return null;
        }
    }

    DhMaterials(Class<?> graphics, Class<?> params, Class<?> wrapper, Class<?> level, Class<?> direction)
            throws ReflectiveOperationException {
        ssao = graphics.getField("enableSsao");
        antialiasing = graphics.getField("enableAntiAliasing");
        projection = params.getField("dhProjectionMatrix");
        scale = projection.getType().getField("m22");
        offset = projection.getType().getField("m23");
        renderPass = wrapper.getMethod("getRenderPass");
        shade = level.getMethod("getShade", direction);
        faces = direction.getEnumConstants();
        if (faces == null || faces.length != shading.length) throw new NoSuchFieldException("DH face order");
    }

    DhMaterials begin(Object level, Runnable saveOpaque) {
        if (CURRENT.get() != null) return null;
        used = false;
        m22 = m32 = 0;
        if (failed) return null;
        try {
            // DH bakes the dimension's face brightness into its mesh before uploading it.
            for (int i = 0; i < shading.length; i++) {
                float value = (float) shade.invoke(level, faces[i]);
                if (value != shading[i]) pipeline = null;
                shading[i] = value;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            fail(e);
            return null;
        }
        this.saveOpaque = saveOpaque;
        CURRENT.set(this);
        return this;
    }

    @Override public void close() {
        saveOpaque = null;
        CURRENT.remove();
    }

    // DH can draw opaque geometry in two passes. Only the first transparent
    // pass sees the complete bed, both with immediate and deferred water.
    public static void beforePass(Object pass) {
        var frame = CURRENT.get();
        if (frame == null || frame.saveOpaque == null || !(pass instanceof Enum<?> stage)
                || !"TRANSPARENT".equals(stage.name())) return;
        var save = frame.saveOpaque;
        frame.saveOpaque = null;
        save.run();
    }

    boolean valid() { return !failed || !used; }
    boolean used() { return used && !failed; }

    public static boolean skipFog() {
        var frame = CURRENT.get();
        return frame != null && frame.used();
    }

    public static RenderPipeline terrain(Object wrapper, RenderPipeline original, Object params) {
        var frame = CURRENT.get();
        if (frame == null || frame.failed) return original;
        try {
            return frame.select(wrapper, original, params);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            frame.fail(e);
            return original;
        }
    }

    private void fail(Throwable e) {
        failed = true;
        Config.LOG.warn("Using the standard Distant Horizons terrain shader", e);
    }

    void readProjection(Object params) throws ReflectiveOperationException {
        // DH stores rows. Its projection near plane can be much closer than its terrain clipping radius.
        var matrix = projection.get(params);
        m22 = scale.getFloat(matrix);
        m32 = offset.getFloat(matrix);
        if (!(m22 >= 0 && m32 > 0 && Float.isFinite(m22 + m32)))
            throw new IllegalStateException("Unsupported DH depth projection");
    }

    private RenderPipeline select(Object wrapper, RenderPipeline original, Object params) throws ReflectiveOperationException {
        readProjection(params);
        if (pipeline == null) {
            var pass = (RenderPass) renderPass.invoke(wrapper);
            var factors = new StringJoiner(", ");
            for (float value : shading) factors.add(Float.toString(value > 0 ? 1f / value : 1f));
            var defines = new ShaderDefines(Map.of("VL_FACE_GAIN", factors.toString()), Set.of());
            var candidate = new TerrainPipeline(original, original.getShaderDefines().withOverrides(defines));
            // Resolve the shader before handing it to DH, which disables rendering on pipeline errors.
            if (RenderSystem.getCompiledPipelineNullable(candidate, pass.activeSubpass()) == null)
                throw new IllegalStateException("Could not compile DH terrain materials");
            pipeline = candidate;
        }
        used = true;
        return pipeline;
    }

    private static final class TerrainPipeline extends RenderPipeline {
        private static final Identifier SHADER = Identifier.fromNamespaceAndPath("voxlumen", "dh/terrain");

        TerrainPipeline(RenderPipeline original, ShaderDefines defines) {
            // Both terrain passes write depth. Alpha carries material bits, including on water.
            super(SHADER, Map.of(ShaderType.VERTEX, SHADER, ShaderType.FRAGMENT, SHADER),
                    defines, original.getBindGroupLayouts(),
                    new ColorTargetState[]{ColorTargetState.DEFAULT}, original.getDepthStencilState(),
                    original.getPolygonMode(), original.isCull(), original.getVertexFormatBindings().toArray(VertexFormat[]::new),
                    original.getPrimitiveTopology(), original.pushConstantSize());
        }
    }
}
