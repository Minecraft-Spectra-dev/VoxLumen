// Binding 13 is scratch after indirect lighting. Rain/snow retain the first
// output-sized plane. Two packed 1/8-resolution HDR maps follow it.
#ifdef WRITE_GLARE
layout(set=0,binding=13,std430) buffer Layers { uint pixels[]; } layers;
#else
layout(set=0,binding=13,std430) readonly buffer Layers { uint pixels[]; } layers;
#endif
uvec2 glareSize() { return (scene.dims.xy+7u)/8u; }
uint glareBase() { return scene.weather.w>0. ? scene.dims.z*scene.dims.w : 0u; }
// A square-root encoding preserves faint falloff near black without requiring
// integer or half-float storage extensions.
uint packGlare(vec3 c) { return packUnorm4x8(vec4(sqrt(max(c,vec3(0))),0)); }
vec3 unpackGlare(uint code) {
    vec3 c=unpackUnorm4x8(code).rgb;
    return c*c;
}
