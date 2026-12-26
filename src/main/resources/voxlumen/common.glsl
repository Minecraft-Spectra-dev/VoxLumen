// Descriptor ABI shared with Frame, View and Kernels. All sizes are in physical pixels.
struct Emitter { vec4 centerPower; vec3 color; uint tag; };
layout(local_size_x=8,local_size_y=8) in;
layout(set=0,binding=1,std430) readonly buffer Scene {
    vec4 rightX, upY, forwardFar;
    vec4 oldRightX, oldUpY, oldForward; // oldForward.w = NGX reconstruction requested
    vec4 eyeDeltaValid;
    vec4 sun, sky;
    uvec4 dims;    // internal xy, output zw
    uvec4 mode;    // frame, path length, filter / samples / glass, camera submerged
    vec4 jitter;   // current xy and previous zw, in internal pixels
    vec4 selected;
    vec4 grading;  // Config.ToneMap, exposure gain, contrast and saturation (last three relative to 1)
    vec4 balance;  // linear RGB gain minus one, vibrance
    vec4 color;    // cosine minus one, sine of hue angle, shadows, highlights
    uvec2 handRange; // x and y each pack a pair of 16-bit internal pixel bounds
    uint reserved;
    float lightCount;
    Emitter lights[64]; // tag packs instance, local cell and six exposed cube faces
    uvec4 objects[]; // vertex buffer device address (lo,hi), number of opaque quads, reserved
} scene;

const uint SKY_BIT=1u<<24, MOVING_BIT=1u<<25, EDGE_BIT=1u<<26, HAND_BIT=1u<<27, SPEC_BIT=1u<<28;
const float PI=3.14159265359;
struct Sample {
    vec3 rgb;
    float age;
    float depth;
    uint packed;
};
uint addressOf(ivec2 p) {
    ivec2 c=clamp(p,ivec2(0),ivec2(scene.dims.xy)-1);
    return uint(c.y)*scene.dims.x+uint(c.x);
}
vec3 rayDirection(ivec2 p) {
    vec2 uv=(vec2(p)+.5+scene.jitter.xy)*2.0/vec2(scene.dims.xy)-1.0;
    return normalize(scene.forwardFar.xyz+scene.rightX.xyz*(uv.x*scene.rightX.w)+scene.upY.xyz*(uv.y*scene.upY.w));
}
uint encodeNormal(vec3 n) { return packSnorm4x8(vec4(n,0)) & 0xffffffu; }
vec3 normalOf(uint packed) { return unpackSnorm4x8(packed).xyz; }
uvec4 encodeSample(Sample a) {
    return uvec4(packHalf2x16(a.rgb.rg),packHalf2x16(vec2(a.rgb.b,a.age)),floatBitsToUint(a.depth),a.packed);
}
Sample decodeSample(uvec4 a) {
    vec2 ba=unpackHalf2x16(a.y);
    return Sample(vec3(unpackHalf2x16(a.x),ba.x),ba.y,uintBitsToFloat(a.z),a.w);
}
float luma(vec3 c) { return dot(c,vec3(.2126,.7152,.0722)); }
bool sameSurface(Sample a, Sample b, float expected) {
    if (((a.packed^b.packed)&(SKY_BIT|MOVING_BIT|EDGE_BIT|HAND_BIT|SPEC_BIT))!=0u) return false;
    if ((a.packed&SKY_BIT)!=0u) return true;
    return abs(expected-b.depth)<max(.045,.024*expected) && dot(normalOf(a.packed),normalOf(b.packed))>.87;
}

// Radiance = deterministic direct term + indirect irradiance * material response.
// Keep primary textures, shadows and emissive detail outside the temporal filter.
uvec4 guideData(vec3 direct,vec3 response) {
    return uvec4(packHalf2x16(direct.rg),packHalf2x16(vec2(direct.b,response.r)),packHalf2x16(response.gb),0u);
}
vec3 composeLight(vec3 indirect,uvec4 g) {
    vec2 p=unpackHalf2x16(g.y);
    return vec3(unpackHalf2x16(g.x),p.x)+indirect*vec3(p.y,unpackHalf2x16(g.z));
}
