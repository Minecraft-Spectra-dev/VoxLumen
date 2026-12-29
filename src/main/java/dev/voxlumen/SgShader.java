package dev.voxlumen;

import com.mojang.renderpearl.api.pipeline.ShaderType;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Material outputs for the SGVK pipelines selected by SgMaterials. Keep the
 * provider's mesh decoding, visibility, atlas sampling and biome blending. */
enum SgShader {
    SHADE, OPAQUE, TRANSLUCENT, MODEL, COMPOSITE, POST;

    static SgShader pass(String path) {
        return switch (path) {
            case "pipeline/lod_shade", "pipeline/lod_shade_arena" -> SHADE;
            case "pipeline/lod_opaque", "pipeline/lod_opaque_solid",
                    "pipeline/lod_opaque_exact", "pipeline/lod_opaque_solid_exact" -> OPAQUE;
            case "pipeline/lod_translucent", "pipeline/lod_translucent_tiles",
                    "pipeline/lod_translucent_exact", "pipeline/lod_translucent_tiles_exact" -> TRANSLUCENT;
            case "pipeline/lod_model", "pipeline/lod_model_exact" -> MODEL;
            case "pipeline/lod_half_composite", "pipeline/lod_half_composite_plain" -> COMPOSITE;
            case "pipeline/lod_ao", "pipeline/lod_edge", "pipeline/lod_beam", "pipeline/lod_beam_exact",
                    "pipeline/lod_dark" -> POST;
            default -> null;
        };
    }

    // Ordinary surfaces use DH's face and light layout. For an emitter,
    // store the exact model emission in bits 3..6 and outdoor light in bit 7.
    private static final String OUTPUT = """
            uint vlKind = vlWater ? 6u : min(vlFace, 5u);
            uint vlSky = ((vlLight & 15u) * 7u + 7u) / 15u;
            uint vlBlock = (((vlLight >> 4u) & 15u) * 3u + 7u) / 15u;
            uint vlTag = vlEmission != 0u ? 7u | (vlEmission << 3u) | ((vlLight & 8u) << 4u)
                                         : vlKind | (vlSky << 3u) | (vlBlock << 6u);
            fragColor = vec4(color.rgb, float(vlTag) / 255.);
            return;
            """;

    private static final String VISIBILITY = """
            uint vlFace = face;
            uint vlLight = light;
            uint vlEmission = (flags >> 8u) & 15u;
            bool vlWater = (flags & 4096u) != 0u;
            """;
    private static final String DIRECT = """
            uint vlFace = uint(maskTile.w);
            uint vlLight = lightData == 0u ? 15u : lightData;
            uint vlEmission = (lightData >> 12u) & 15u;
            bool vlWater = (faceData.x & (1u << 21u)) != 0u;
            """;
    private static final String MODEL_FACE = """
            uint vlFace = (modelBits.y >> 8u) & 7u;
            uint vlLight = (modelBits.y & 0x80000000u) == 0u ? 15u : modelBits.y >> 16u;
            uint vlEmission = (modelBits.y >> 12u) & 15u;
            bool vlWater = false;
            """;

    String adapt(String text, ShaderType type) {
        if (type == ShaderType.VERTEX) {
            // Normally SGVK only passes lightData to level zero for smooth
            // lighting. Send raw light levels at every LOD in the same varying.
            return switch (this) {
                case OPAQUE, TRANSLUCENT -> atVertexEnd(text, "lightData =", """
                        lightData = 0x80000000u | (light & 255u) | (((flags >> 8u) & 15u) << 12u);
                        """);
                case MODEL -> model(text);
                default -> text;
            };
        }
        if (type != ShaderType.FRAGMENT || this == POST) return text;
        if (this == COMPOSITE) return composite(text);
        if (this == MODEL) return before(text, "fragColor = apply_fog(", MODEL_FACE + OUTPUT);
        if (this == SHADE && matches(text, "cf285006223b948f675f9ff475fd8a8bde2210ab22a9c17c09cc00552496a614"))
            return terrainFilter(visibleTerrain(text));
        if (this == SHADE) text = terrainFilter(text);
        // Both paths have finished applying their biome tint at this point.
        // Returning here lets the compiler eliminate lightmap and fog work.
        return before(text, this == SHADE ? "color.rgb *= vertexColor" : "vec3 lit = vertexColor",
                (this == SHADE ? VISIBILITY : DIRECT) + OUTPUT);
    }

    // A resource pack may read a value SGVK 0.1.0 would overwrite, or
    // introduce implicit derivatives. Only specialize the inspected source.
    private static boolean matches(String text, String expected) {
        try {
            byte[] source = text.replace("\r\n", "\n").strip().getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source)).equals(expected);
        } catch (NoSuchAlgorithmException ignored) {
            return false;
        }
    }

    // Keep raw light, the world coordinates for variants, and biome tint.
    // The ID pass already resolved coverage. The leaf filter replaces both
    // RGB and tint, and material tags replace the shaded surface's alpha.
    private static String visibleTerrain(String text) {
        int light = unique(text, "float shade ="), world = unique(text, "ivec3 world =");
        int runs = unique(text, "fragChunk ="), uv = unique(text, "float vTex = cellUV.y;");
        int sample = unique(text, "if (LodTexture.x > 1.5) {"), leaves = unique(text, "if (((meta >> 24)");
        int alpha = unique(text, "color.a = aoMode"), tint = unique(text, "vec3 tintColor =");
        int twin = unique(text, "float twin =");
        return text.substring(0, light) + text.substring(world, runs) + text.substring(uv, sample)
                + text.substring(leaves, alpha) + "else {\n" + text.substring(sample, leaves) + "}\n"
                + text.substring(tint, twin) + VISIBILITY + OUTPUT + "}\n";
    }

    // SGVK's ID pass chooses one mip for both axes. Reuse its directional
    // sampler on oblique solid faces, including the matching tint samples.
    private static String terrainFilter(String text) {
        String gate = "if (LodTexture.x > 1.5) {";
        String limit = "max(LodTexture.x, 1.0)";
        int at = text.indexOf(gate);
        if (at < 0 || at != text.lastIndexOf(gate) || text.indexOf(limit) != text.lastIndexOf(limit)
                || !text.contains("max(minor, 1.0e-4)), floor(major)), 1.0, " + limit)
                || !text.contains("uint meta = face") || !text.contains("float lod = float(id.y")
                || !text.contains("uint flags = m2.y;") || !text.contains("vec3 normal = face < 2u")
                || !text.contains("footprint(relativePos, tu, tv, dx, dy);"))
            return text;

        // Cutouts and leaves use separate coverage rules. Keep shaded
        // faces (bit 3) and exclude crossed quads, vegetation and fluids.
        // At 32 texels even two taps would still read the atlas's 1x1 mip.
        return text.replace(gate, """
                float vlFacing = dot(normal, relativePos);
                bool vlSolid = (meta & ((1u << 21) | (1u << 24))) == 0u
                            && (flags & (8u | 32u | 64u | 128u | 4096u)) == 8u;
                if (LodTexture.x > 1.5 || (vlSolid && lod >= 1.0
                        && 2.0 * vlFacing * vlFacing < dot(relativePos, relativePos))) {
                """).replace(limit, "(LodTexture.x > 1.5 ? LodTexture.x : "
                        + "(major >= 1.5 * minor && major < 32.0 ? 2.0 : 1.0))");
    }

    private static String model(String text) {
        // Leave model selection, tint and geometry intact. Light, directional
        // shading and occlusion are supplied by the ray pass for both layers.
        String light = "#include <sgvulkanite:lodlight.glsl>";
        String model = "#include <sgvulkanite:modelquad.glsl>";
        unique(text, light);
        unique(text, model);
        text = text.replace(light, "#define textureLod(s, p, l) vec4(1.)\n" + light + "\n#undef textureLod")
                .replace(model, "#define minecraft_mix_light(a, b, n, c) (c)\n" + model + "\n#undef minecraft_mix_light");
        int call = unique(text, "(entry, bakedLight, q,");
        int start = text.lastIndexOf('\n', call) + 1;
        if (start <= unique(text, "ModelQuad q;")) throw new IllegalArgumentException("Unknown SGVK model shader");
        // Only clear the two shading flags on the already culled quad.
        // The baked data still determines the dimensions of merged models.
        text = text.substring(0, start) + "q.bits &= ~(16u | 512u);\nq.baked = false;\n" + text.substring(start);
        return atVertexEnd(text, "ModelQuad q;", """
                uint vlEmission = (q.bits & 8192u) == 0u ? max((q.bits >> 5u) & 15u, (q.m2.y >> 8u) & 15u) : 0u;
                modelBits.y |= 0x80000000u | ((q.bits & 7u) << 8u) | (vlEmission << 12u) | ((entry.w >> 24u) << 16u);
                """);
    }

    // Retain SGVK's reconstruction filter for color. Pick the material of the
    // winning reversed-Z sample instead of interpolating a packed bit field.
    private static String composite(String text) {
        String init = "float depth = 0.0;", select = "depth = max(depth, d);", store = "gl_FragDepth = depth;";
        if (!text.contains(init) || !text.contains(select) || !text.contains(store))
            throw new IllegalArgumentException("Unknown SGVK half-resolution composite");
        return text.replace(init, init + "\nfloat vlTag = 0., vlBest = -1.;")
                .replace(select, """
                        if (d > depth || (d == depth && w > vlBest)) {
                            vlTag = texelFetch(LodSmall, t, 0).a;
                            vlBest = w;
                        }
                        """ + select)
                .replace(store, "fragColor.a = vlTag;\n" + store);
    }

    private static String atVertexEnd(String text, String anchor, String body) {
        int end = text.lastIndexOf('}');
        if (end < unique(text, anchor)) throw new IllegalArgumentException("Unknown SGVK vertex shader");
        return text.substring(0, end) + body + text.substring(end);
    }

    private static String before(String text, String anchor, String body) {
        int at = unique(text, anchor);
        return text.substring(0, at) + body + text.substring(at);
    }

    private static int unique(String text, String anchor) {
        int i = text.indexOf(anchor);
        if (i < 0 || i != text.lastIndexOf(anchor))
            throw new IllegalArgumentException("Missing or ambiguous SGVK material output: " + anchor);
        return i;
    }
}
