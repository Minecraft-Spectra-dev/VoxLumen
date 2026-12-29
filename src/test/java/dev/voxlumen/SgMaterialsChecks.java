package dev.voxlumen;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.*;
import com.mojang.renderpearl.frontend.FrontendRenderPipeline;
import net.minecraft.resources.Identifier;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/** Exercise the SGVK pass contract with synthetic shader identifiers. */
final class SgMaterialsChecks {
    private static RenderPipeline descriptor(String path) {
        var shader = Identifier.fromNamespaceAndPath("voxlumen", "test");
        return RenderPipeline.builder().withLocation(Identifier.fromNamespaceAndPath("sgvulkanite", "pipeline/" + path))
                .withVertexShader(shader).withFragmentShader(shader).withShaderDefine("TEST_MARKER")
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withCull(false).withPushConstantSize(16)
                .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
                .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false, 2f, .5f)).build();
    }

    private static FrontendRenderPipeline compiled(RenderPipeline source, RenderPassLayout.Subpass pass) {
        return new FrontendRenderPipeline(source.getLocation().toString(), null, null, null, List.of(),
                source.getColorTargetStates(), true, source.pushConstantSize(), pass);
    }

    static void run() {
        terrainFilter();
        customFragments();
        if (SgMaterials.transitionClock(232) != 232) throw new AssertionError("Ordinary SGVK transition");
        try (var ignored = SgMaterials.begin(null, null, new DistantOpaque(), true)) {
            for (int start : new int[]{0, 206, 235, 255}) for (int elapsed = 0; elapsed < 50; elapsed++) {
                int phase = (int) SgMaterials.transitionClock((start + elapsed) & 255);
                if (((phase - start) & 255) < 50) throw new AssertionError("Mixed tile depths at wrap");
            }
        }
        var pass = RenderPassLayout.simple("SGVK", GpuFormat.RGBA8_UNORM, 1, GpuFormat.D32_FLOAT).subpass(0);
        var opaque = descriptor("lod_opaque");
        SgMaterials.remember(opaque);
        var untouched = compiled(opaque, pass);
        var shade = descriptor("lod_shade");
        var onlyColor = RenderPassLayout.simple("shade", GpuFormat.RGBA8_UNORM, 1).subpass(0);
        SgMaterials.remember(shade);
        try (var scope = SgMaterials.begin(null, null, new DistantOpaque(), true)) {
            if (SgMaterials.detailScale(.51) != 1.
                    || CompletableFuture.supplyAsync(() -> SgMaterials.detailScale(.51)).join() != .51)
                throw new AssertionError("SGVK detail correction escaped the material pass");
            if (SgMaterials.meshShading(true) || SgMaterials.meshShading(false)
                    || !CompletableFuture.supplyAsync(() -> SgMaterials.meshShading(true)).join())
                throw new AssertionError("SGVK mesh selection must stay local to this material draw");
            var original = compiled(shade, onlyColor);
            var result = SgMaterials.select(original, (material, layout) -> {
                if (layout != onlyColor) throw new AssertionError("SGVK visibility buffer needs no depth target");
                var source = "void main() {color.rgb *= vertexColor;}";
                var fragment = SgMaterials.shader(material, ShaderType.FRAGMENT, source);
                if (SgMaterials.shader(shade, ShaderType.FRAGMENT, source) != source
                        || !fragment.contains("uint vlFace = face;")
                        || !fragment.contains("7u | (vlEmission << 3u) | ((vlLight & 8u) << 4u)"))
                    throw new AssertionError("SGVK pre-lighting output escaped material descriptor");
                return compiled(material, layout);
            });
            if (result == original || !scope.materials() || scope.failed())
                throw new AssertionError("SGVK deferred material pipeline");
            var water = descriptor("lod_translucent_exact");
            SgMaterials.remember(water);
            SgMaterials.select(compiled(water, pass), (candidate, layout) -> {
                var state = candidate.getColorTargetStates().getFirst();
                if (!state.writeAlpha() || state.blendFunction().isPresent() || !candidate.getDepthStencilState().writeDepth())
                    throw new AssertionError("SGVK water lost its tag or mixed with the opaque color");
                return compiled(candidate, layout);
            });
            if (!scope.used()) throw new AssertionError("SGVK exact depth pass");
        }
        if (!SgMaterials.meshShading(true) || SgMaterials.meshShading(false))
            throw new AssertionError("SGVK mesh preference changed after material draw");
        if (SgMaterials.detailScale(.51) != .51) throw new AssertionError("SGVK detail override survived draw");
        try (var ignored = SgMaterials.begin(null, null, new DistantOpaque(), false)) {
            if (SgMaterials.detailScale(.51) != .51) throw new AssertionError("SGVK fallback detail changed");
        }
        var model = SgShader.MODEL.adapt("void main() {fragColor = apply_fog(color);}", ShaderType.FRAGMENT);
        if (!model.contains("uint vlEmission = (modelBits.y >> 12u) & 15u;")
                || !model.contains("vlEmission << 3u"))
            throw new AssertionError("SGVK model emission lost its original level");
        try {
            SgShader.OPAQUE.adapt("void main() {}", ShaderType.FRAGMENT);
            throw new AssertionError("Unrecognized SGVK shader silently treated as materials");
        } catch (IllegalArgumentException expected) {}
        for (var name : List.of("lod_translucent", "lod_translucent_tiles")) {
            var source = descriptor(name);
            SgMaterials.remember(source);
            var original = compiled(source, pass);
            var wrong = compiled(source, RenderPassLayout.simple("other", GpuFormat.R8_UNORM, 1, GpuFormat.D32_FLOAT).subpass(0));
            if (SgMaterials.select(original) != original) throw new AssertionError("SGVK outside its draw");
            RenderPipeline[] cached = new RenderPipeline[1];
            BiFunction<RenderPipeline, RenderPassLayout.Subpass, CompiledRenderPipeline> compile = (candidate, subpass) -> {
                if (cached[0] != null && candidate != cached[0]) throw new AssertionError("SGVK descriptor churn");
                cached[0] = candidate;
                if (subpass != pass || !source.getShaders().equals(candidate.getShaders())
                        || !source.getShaderDefines().equals(candidate.getShaderDefines())
                        || !source.getBindGroupLayouts().equals(candidate.getBindGroupLayouts())
                        || source.isCull() != candidate.isCull() || candidate.pushConstantSize() != 16)
                    throw new AssertionError("SGVK pipeline layout changed");
                return compiled(candidate, pass);
            };
            try (var scope = SgMaterials.begin(null, null, new DistantOpaque(), false)) {
                if (!SgMaterials.meshShading(true)) throw new AssertionError("SGVK fallback must retain mesh shading");
                if (SgMaterials.select(untouched, compile) != untouched || SgMaterials.select(wrong, compile) != wrong
                        || scope.used() || cached[0] != null) throw new AssertionError("Unrelated SGVK pass");
                if (CompletableFuture.supplyAsync(() -> SgMaterials.select(original, compile)).join() != original)
                    throw new AssertionError("SGVK binding escaped the draw thread");
                if (SgMaterials.select(original, compile) == original || !scope.used()) throw new AssertionError(name);
                SgMaterials.select(original, compile);
                var blend = cached[0].getColorTargetStates().getFirst().blendFunction().orElseThrow();
                if (!blend.color().equals(BlendFunction.TRANSLUCENT.color())
                        || !blend.alpha().equals(new BlendEquation(BlendFactor.ZERO, BlendFactor.ZERO, BlendOp.ADD))
                        || !cached[0].getDepthStencilState().equals(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true, 2f, .5f))
                        || source.getDepthStencilState().writeDepth())
                    throw new AssertionError("SGVK depth or alpha marker");
            }
            if (SgMaterials.select(original) != original) throw new AssertionError("SGVK scope leaked");
        }
    }

    private static void customFragments() {
        // The usual anchors alone do not prove that the light, alpha,
        // original atlas color and twin are unused by this resource pack.
        String terrain = """
                void main() {
                    float shade = customShade();
                    ivec3 world = origin;
                    fragChunk = world.xz;
                    if (shade == 0.0) discard;
                    float vTex = cellUV.y;
                    if (LodTexture.x > 1.5) { color = atlas(vTex); }
                    if (((meta >> 24) & 1u) != 0u && level != 0) { color *= leaf(); }
                    color.a = aoMode;
                    vec3 tintColor = tint(color.a);
                    float twin = neighbor();
                    color.rgb += tintColor * shade * twin;
                    color.rgb *= vertexColor;
                }
                """;
        String original = terrain.substring(0, terrain.indexOf("color.rgb *= vertexColor"));
        for (String path : List.of("lod_shade", "lod_shade_arena")) {
            String output = SgShader.pass("pipeline/" + path).adapt(terrain, ShaderType.FRAGMENT);
            if (!output.startsWith(original + "uint vlFace = face;"))
                throw new AssertionError("SGVK resource pack lost its color, coverage or tag in " + path);
        }
    }

    private static void terrainFilter() {
        var source = """
                float taps = clamp(min(ceil(major / max(minor, 1.0e-4)), floor(major)), 1.0, max(LodTexture.x, 1.0));
                uint meta = face;
                float lod = float(id.y);
                uint flags = m2.y;
                vec3 normal = face < 2u ? vec3(0, 1, 0) : vec3(1, 0, 0);
                if (LodTexture.x > 1.5) {
                    footprint(relativePos, tu, tv, dx, dy);
                }
                color.rgb *= vertexColor;
                """;
        var filtered = SgShader.SHADE.adapt(source, ShaderType.FRAGMENT);
        if (!filtered.contains("LodTexture.x > 1.5 || (vlSolid && lod >= 1.0")
                || !filtered.contains("LodTexture.x > 1.5 ? LodTexture.x :")
                || !filtered.contains("major < 32.0 ? 2.0 : 1.0"))
            throw new AssertionError("SGVK solid terrain filter lost its tap limit or user preference");
        var variant = SgShader.SHADE.adapt(source.replace("footprint(", "other("), ShaderType.FRAGMENT);
        if (variant.contains("vlSolid") || !variant.contains("max(LodTexture.x, 1.0)")
                || !variant.contains("uint vlFace = face;"))
            throw new AssertionError("Unknown SGVK sampling path must keep material output unchanged");
    }
}
