package dev.voxlumen;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.*;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.frontend.FrontendRenderPipeline;
import net.minecraft.resources.Identifier;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;

/** Capture SGVK's two visible surfaces, without changing its regular renderer. */
public final class SgMaterials implements AutoCloseable {
    private static final ThreadLocal<SgMaterials> CURRENT = new ThreadLocal<>();
    private static final Map<String, Source> SOURCES = new ConcurrentHashMap<>();
    private static final List<GpuFormat> TARGETS = List.of(GpuFormat.RGBA8_UNORM, GpuFormat.D32_FLOAT);
    private static final List<GpuFormat> COLOR_ONLY = List.of(GpuFormat.RGBA8_UNORM);
    private static final String PREFIX = "voxlumen:sgvulkanite/";
    private static volatile boolean emptySeam;
    private final SgMaterials previous = CURRENT.get();
    private final VulkanGpuTextureView color, depth;
    private final DistantOpaque opaque;
    private final boolean enabled;
    private VulkanGpuTextureView smallColor, smallDepth;
    private boolean used, materials, failed, deferOpaque, pendingOpaque;

    private SgMaterials(VulkanGpuTextureView color, VulkanGpuTextureView depth, DistantOpaque opaque, boolean enabled) {
        this.color = color;
        this.depth = depth;
        this.opaque = opaque;
        this.enabled = enabled;
        opaque.reset();
    }

    static SgMaterials begin(VulkanGpuTextureView color, VulkanGpuTextureView depth, DistantOpaque opaque, boolean enabled) {
        var scope = new SgMaterials(color, depth, opaque, enabled);
        CURRENT.set(scope);
        return scope;
    }

    boolean used() { return used; }
    boolean failed() { return failed; }
    boolean materials() { return materials; }

    // SGVK normally reduces geometry detail based on the monitor's angular
    // resolution. The material pass supplies depth and normals to secondary
    // rays and temporal reconstruction, so use the output grid for selection.
    // SGVK still applies its own detailPixels and render-distance settings.
    public static double detailScale(double original) {
        return materialPass() ? 1.0 : original;
    }

    public static boolean materialPass() {
        var scope = CURRENT.get();
        return scope != null && scope.enabled && !scope.failed;
    }

    // Both horizontal axes of a 32x32 tile can contribute to its screen
    // width. If even that lower bound exceeds SGVK's estimate, use their
    // harmonic mean. It lets thin banks split without a very wide tile
    // driving the estimate up by more than one level.
    public static double cellFootprint(double original, double widthPixels) {
        double lateral = widthPixels / 64.0;
        if (!(lateral > original && original > 0 && Double.isFinite(lateral))) return original;
        return 2 * original * lateral / (original + lateral);
    }

    // In 0.1.0 each live transition lasts 50 ticks. Evaluating the end
    // of the fade keeps its incoming surface intact for secondary rays,
    // instead of alternating two different world depths in a 4x4 pattern.
    public static float transitionClock(float clock) {
        return materialPass() ? ((int) clock + 50) & 255 : clock;
    }

    public static boolean meshShading(boolean enabled) {
        if (!enabled) return false;
        var scope = CURRENT.get();
        return scope == null || !scope.enabled || scope.failed;
    }

    VulkanGpuTextureView opaqueColor() { return smallColor != null && smallDepth != null ? smallColor : opaque.color(); }
    VulkanGpuTextureView opaqueDepth() { return smallColor != null && smallDepth != null ? smallDepth : opaque.depth(); }

    static boolean composite(String name) {
        return switch (name) {
            case "sgvulkanite:pipeline/lod_half_composite", "sgvulkanite:pipeline/lod_half_composite_plain",
                    PREFIX + "pipeline/lod_half_composite", PREFIX + "pipeline/lod_half_composite_plain" -> true;
            default -> false;
        };
    }

    // The half-resolution renderer keeps both unblended textures alive until
    // the next frame. Borrow those inputs before water overwrites the main view.
    static void sampled(String uniform, GpuTextureView view) {
        var scope = CURRENT.get();
        if (scope == null || !scope.materials || !(view instanceof VulkanGpuTextureView vk)) return;
        if ("LodSmall".equals(uniform) && SeedGenVulkanite.usable(vk, GpuFormat.RGBA8_UNORM)) scope.smallColor = vk;
        if ("SmallDepth".equals(uniform) && SeedGenVulkanite.usable(vk, GpuFormat.D32_FLOAT)) scope.smallDepth = vk;
    }

    // SGVK draws models into the full-size target after its half-resolution
    // composite. On known versions, wait until the last opaque pass finishes
    // to copy the combined result once, and skip the copy on dry frames.
    public static void deferOpaque() {
        var scope = CURRENT.get();
        if (scope != null) scope.deferOpaque = true;
    }

    public static void beforeWater() {
        var scope = CURRENT.get();
        if (scope != null && scope.pendingOpaque && !scope.failed) scope.capture();
    }

    private void capture() {
        pendingOpaque = false;
        if (opaque.capture(color, depth, deferOpaque)) smallColor = smallDepth = null;
    }

    public static void finished(String name, List<GpuTextureView> attachments) {
        var scope = CURRENT.get();
        if (scope == null || !scope.materials || !name.startsWith(PREFIX)
                || attachments.isEmpty() || attachments.getFirst() != scope.color) return;
        SgShader shader = SgShader.pass(name.substring(PREFIX.length()));
        if (shader != SgShader.MODEL && shader != SgShader.SHADE && shader != SgShader.OPAQUE) return;
        if (scope.deferOpaque) scope.pendingOpaque = true;
        else scope.capture();
    }

    @Override public void close() {
        if (previous == null) CURRENT.remove();
        else CURRENT.set(previous);
    }

    // Minecraft may precompile these on a worker. Keep only descriptors, leaving
    // compilation, caching and disposal of GPU objects to the current PipelineCache.
    public static void remember(RenderPipeline pipeline) {
        var id = pipeline.getLocation();
        if (!"sgvulkanite".equals(id.getNamespace())) return;
        var shader = SgShader.pass(id.getPath());
        if (shader != null) SOURCES.put(id.toString(), new Source(pipeline, shader));
    }

    // Compilation can happen on a worker. Only the new descriptor identifies
    // a material shader. The ordinary SGVK program is never patched in place.
    public static String shader(RenderPipeline pipeline, ShaderType type, String text) {
        // Check the loaded fragment shader too. Resource packs can replace it.
        if (type == ShaderType.FRAGMENT && pipeline.getLocation().getPath().equals("pipeline/lod_seam_vanilla")
                && pipeline.getLocation().getNamespace().equals("sgvulkanite")) {
            emptySeam = text != null && text.replaceAll("\\s+", "").endsWith(
                    "voidmain(){#ifdefVANILLAif(texelFetch(VanillaDepth,ivec2(gl_FragCoord.xy),0).r==0.0){discard;}gl_FragDepth=0.0;#endif}");
        }
        return text != null && pipeline instanceof MaterialPipeline material
                ? material.shader.adapt(text, type) : text;
    }

    public static boolean skipVanillaSeam(GpuTextureView depth) {
        return SeedGenVulkanite.consumeClear(depth) && emptySeam && materialPass();
    }

    public static CompiledRenderPipeline select(CompiledRenderPipeline original) {
        return select(original, RenderSystem::getCompiledPipelineNullable);
    }

    static CompiledRenderPipeline select(CompiledRenderPipeline original,
            BiFunction<RenderPipeline, RenderPassLayout.Subpass, CompiledRenderPipeline> compile) {
        var scope = CURRENT.get();
        if (scope == null || !(original instanceof FrontendRenderPipeline pipeline)) return original;
        var source = SOURCES.get(pipeline.name());
        if (source == null) return original;
        var subpass = pipeline.subpass();
        if (subpass == null) return original;
        var formats = subpass.renderPassLayout().attachmentFormats();
        var shader = source.shader;
        if (!TARGETS.equals(formats) && !((shader == SgShader.SHADE || shader == SgShader.POST)
                && COLOR_ONLY.equals(formats))) return original;
        if (scope.enabled && !scope.failed && (shader != SgShader.POST || scope.materials)) {
            try {
                if (source.material == null) source.material = new MaterialPipeline(source.original, shader);
                var selected = compile.apply(source.material, subpass);
                if (selected == null) throw new IllegalStateException("SGVK material pipeline unavailable");
                scope.materials = true;
                if (shader == SgShader.TRANSLUCENT) scope.used = true;
                return selected;
            } catch (RuntimeException | LinkageError e) {
                scope.failed = true;
                Config.LOG.warn("Using standard SeedGen Vulkanite shading after {}", pipeline.name(), e);
            }
        }
        if (shader != SgShader.TRANSLUCENT || source.failed) return original;
        try {
            if (source.marked == null) source.marked = new MarkedPipeline(source.original);
            var marked = compile.apply(source.marked, subpass);
            if (marked == null) throw new IllegalStateException("SGVK translucent pipeline unavailable");
            scope.used = true;
            return marked;
        } catch (RuntimeException | LinkageError e) {
            source.failed = true;
            Config.LOG.warn("Using standard SeedGen Vulkanite transparency for {}", pipeline.name(), e);
            return original;
        }
    }

    private static final class Source {
        final RenderPipeline original;
        final SgShader shader;
        RenderPipeline material, marked;
        boolean failed;

        Source(RenderPipeline original, SgShader shader) {
            this.original = original;
            this.shader = shader;
        }
    }

    private static final class MaterialPipeline extends RenderPipeline {
        final SgShader shader;

        MaterialPipeline(RenderPipeline original, SgShader shader) {
            super(Identifier.fromNamespaceAndPath("voxlumen", "sgvulkanite/" + original.getLocation().getPath()),
                    original.getShaders(), original.getShaderDefines(), original.getBindGroupLayouts(),
                    colors(original, shader), shader == SgShader.TRANSLUCENT ? depth(original.getDepthStencilState())
                            : original.getDepthStencilState(), original.getPolygonMode(), original.isCull(),
                    original.getVertexFormatBindings().toArray(VertexFormat[]::new),
                    original.getPrimitiveTopology(), original.pushConstantSize());
            this.shader = shader;
        }

        private static ColorTargetState[] colors(RenderPipeline original, SgShader shader) {
            var color = original.getColorTargetStates().getFirst();
            // The alpha component stores discrete data, including on water.
            // Optional post passes may only modify the RGB channels.
            if (shader == SgShader.POST)
                return new ColorTargetState[]{new ColorTargetState(color.blendFunction(), color.writeMask() & ColorTargetState.WRITE_COLOR)};
            return new ColorTargetState[]{ColorTargetState.DEFAULT};
        }
    }

    private static DepthStencilState depth(DepthStencilState state) {
        return new DepthStencilState(state.depthTest(), true, state.depthBiasScaleFactor(),
                state.depthBiasConstant(), state.stencilTest());
    }

    /** Fallback for versions with an incompatible shader interface. */
    private static final class MarkedPipeline extends RenderPipeline {
        MarkedPipeline(RenderPipeline original) {
            super(Identifier.fromNamespaceAndPath("voxlumen", "sgvulkanite/compat/" + original.getLocation().getPath()),
                    original.getShaders(), original.getShaderDefines(), original.getBindGroupLayouts(),
                    colors(original), depth(original.getDepthStencilState()), original.getPolygonMode(), original.isCull(),
                    original.getVertexFormatBindings().toArray(VertexFormat[]::new),
                    original.getPrimitiveTopology(), original.pushConstantSize());
        }

        private static ColorTargetState[] colors(RenderPipeline original) {
            var colors = original.getColorTargetStates();
            if (colors.size() != 1 || !colors.getFirst().writeAlpha())
                throw new IllegalArgumentException("Unexpected SGVK color targets");
            var color = colors.getFirst();
            var blend = color.blendFunction().orElseThrow();
            // Preserve SGVK's RGB blending. Alpha zero tags a translucent surface
            // for the ray pass, which also checks depth to exclude empty sky.
            var zero = new BlendEquation(BlendFactor.ZERO, BlendFactor.ZERO, BlendOp.ADD);
            return new ColorTargetState[]{new ColorTargetState(Optional.of(new BlendFunction(blend.color(), zero)),
                    color.writeMask())};
        }

    }
}
