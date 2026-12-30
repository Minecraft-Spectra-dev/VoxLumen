// The front layer is always at the provider's native resolution. A separate
// opaque layer, when present, may use a different texel grid.
const uint DH_MATERIALS=1u, SG_COLOR=2u, SG_TRANSLUCENT=3u, SG_MATERIALS=4u;
const uint LOD_MASK=32u;
#if defined(TRACE_RR) || defined(OPEN_RR) || defined(INTEGRATED_NATIVE)
// These variants require the terrain provider to be absent.
bool lodEnabled() { return false; }
bool lodMaterials() { return false; }
bool lodOpaqueLayer() { return false; }
bool lodMesh() { return false; }
#else
bool lodEnabled() { return (scene.effects&(1u<<15))!=0u; }
bool lodMesh() { return (scene.effects&(1u<<18))!=0u; }
bool lodMaterials() { return scene.distantMode==DH_MATERIALS || scene.distantMode==SG_MATERIALS; }
bool lodOpaqueLayer() { return (scene.effects&(1u<<17))!=0u; }
#endif

// Scene.select admits sections by centre plus a half diagonal. A camera
// ray can reach the far corner of the same resident section, one full
// diagonal beyond the nominal sphere. Do not clip it halfway through.
float cameraRange() {
    return scene.forwardFar.w+(lodEnabled() && lodMaterials()?28.:0.);
}
ivec2 lodSize(bool opaque) {
    return opaque && lodOpaqueLayer() ? textureSize(images[61],0) : textureSize(images[63],0);
}
vec4 lodTexel(ivec2 p,bool opaque) {
    return opaque && lodOpaqueLayer() ? texelFetch(images[60],p,0) : texelFetch(images[62],p,0);
}
float lodZ(ivec2 p,bool opaque) {
    float raw=opaque && lodOpaqueLayer() ? texelFetch(images[61],p,0).r : texelFetch(images[63],p,0).r;
    // Reversed Z at world-border scale has valid values below 1e-10.
    if((scene.effects&(1u<<16))!=0u ? raw>=1. : raw<=0.)return 0.;
    if(scene.distantMode==0u)return scene.forwardFar.w;
    float z=scene.distantProjection.y/(raw+scene.distantProjection.x);
    return z>0. && !isinf(z) ? z : 0.;
}
vec2 lodCameraUV(ivec2 pixel) {
    return (vec2(pixel)+.5+scene.jitter.xy)/vec2(scene.dims.xy)+scene.lodShift.xy;
}
vec3 distantPoint(ivec2 p,ivec2 size,float z) {
    // The opaque and translucent grids can differ. Both share a UV shift.
    vec2 ndc=((vec2(p)+.5)/vec2(size)-scene.lodShift.xy)*2.-1.;
    return z*(scene.forwardFar.xyz+scene.rightX.xyz*(ndc.x*scene.rightX.w)
            +scene.upY.xyz*(ndc.y*scene.upY.w));
}
uint lodData(vec4 texel) { return uint(round(255.*texel.a)); }
vec3 lodFace(uint tag,vec3 p) {
    const vec3 face[6]=vec3[](vec3(0,-1,0),vec3(0,1,0),vec3(0,0,-1),vec3(0,0,1),vec3(-1,0,0),vec3(1,0,0));
    vec3 n=face[tag<6u?tag:1u];
    return scene.curve.x==0. ? n : terrainRotate(n,terrainFrame(p));
}
