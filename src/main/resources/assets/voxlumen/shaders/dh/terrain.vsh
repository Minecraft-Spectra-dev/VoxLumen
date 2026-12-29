#version 330
#extension GL_ARB_separate_shader_objects : require
#include <distanthorizons:terrain_decode.glsl>

// DH owns the quad buffers and these uniform layouts.
layout(std140) uniform vertUniqueUniformBlock { ivec3 section; };
layout(std140) uniform vertSharedUniformBlock {
    bool whiteWorld;
    float baseY, expansion, curvature;
    vec4 temporal;
    ivec4 eyeCell;
    vec4 eyeFraction;
    mat4 worldToClip;
};

layout(location=0) out vec3 relative;
layout(location=1) out vec3 tint;
layout(location=2) out vec2 uv;
layout(location=3) flat out uvec3 surface;

vec2 faceUv(uint face, vec3 p) {
    if (face < 2u) return vec2(p.x, face == 0u ? -p.z : p.z);
    float s = face < 4u ? p.x : p.z;
    return vec2(face == 2u || face == 5u ? -s : s, -p.y);
}

void main() {
    DhVertex v = dh_decodeVertex(gl_VertexIndex);
    relative = vec3(section - eyeCell.xyz) + v.position - eyeFraction.xyz;
    // Expand horizontal seams using the two signed offsets in each quad.
    uvec2 edges = (uvec2(v.meta) >> uvec2(8, 12)) & 3u;
    relative.xz += expansion * (vec2(edges & 1u) - vec2(edges & 2u));
    float radius = curvature + baseY + v.position.y;
    float span = length(relative.xz);
    if (abs(curvature) > 1. && abs(radius) > .001 && span > .001) {
        float angle = span / radius;
        relative.xz *= sin(angle) / angle;
        float halfSine = sin(.5 * angle);
        relative.y -= 2. * radius * halfSine * halfSine;
    }
    if ((v.flags & DH_FLAT_NEAR_SIDE_FLAG) != 0u) relative *= .999;
    gl_Position = worldToClip * vec4(relative, 1.);

    bool model = (v.flags & DH_MODEL_UV_FLAG) != 0u;
    uv = model ? v.modelUv : faceUv(v.normalIndex, v.position);
    const float gain[6] = float[6](VL_FACE_GAIN);
    tint = whiteWorld ? vec3(1.) : v.color.rgb * gain[min(v.normalIndex, 5u)];

    // Preserve the biome tint of water without baking the atlas wave pattern.
    // Only DH's LAVA and ILLUMINATED tags identify a source. A lit face can
    // have block light 15 without being emissive.
    bool water = v.material == 12u;
    bool source = v.material == 6u || v.material == 15u;
    uint kind = water ? 6u : source ? 7u : min(v.normalIndex, 5u);
    // LodQuadBuilder.packRecordLight stores sky in the low nibble and block in the high one.
    uvec2 light = (uvec2(v.meta) >> uvec2(0, 4)) & 15u;
    uvec2 encoded = (light * uvec2(7u, 3u) + 7u) / 15u;
    surface = uvec3(water ? 0u : v.textureTileId, uint(model), kind | (encoded.x << 3u) | (encoded.y << 6u));
}
