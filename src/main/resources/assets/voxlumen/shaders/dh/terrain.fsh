#version 330
#extension GL_ARB_separate_shader_objects : require

layout(location=0) in vec3 relative;
layout(location=1) in vec3 tint;
layout(location=2) in vec2 uv;
layout(location=3) flat in uvec3 surface;
layout(location=0) out vec4 material;
uniform sampler2D uBlockAtlas;
layout(std140) uniform fragUniformBlock {
    float clipDistance;
    float noiseIntensity;
    int noiseSteps, noiseLimit;
    bool dither, noise;
};

void main() {
    if (length(relative) < clipDistance) discard;
    vec3 base = tint;
    if (surface.x != 0u) {
        // Each 16x16 atlas tile modulates the baked biome tint. Keep the derivatives
        // continuous across repeating faces, including when a single quad spans many blocks.
        vec2 tile = vec2(surface.x & 255u, surface.x >> 8u);
        vec2 scale = 16. / vec2(textureSize(uBlockAtlas, 0));
        vec2 local = surface.y == 0u ? fract(uv) : clamp(uv, 0., .9999);
        vec4 texel = textureGrad(uBlockAtlas, (tile + local) * scale, dFdx(uv) * scale, dFdy(uv) * scale);
        if (surface.y != 0u && texel.a < .5) discard;
        base *= mix(vec3(1.), 2. * texel.rgb, texel.a);
    }
    material = vec4(clamp(base, 0., 1.), float(surface.z) / 255.);
}
