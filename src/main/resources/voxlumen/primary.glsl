// The simple pass writes complete primary results or tags the pixel for
// trace.comp. No continuation or partially shaded ray crosses this boundary.
const uint AIR_PRIMARY=1u<<20, RETRY_PRIMARY=0xffffffffu;
// Local, non-directional fill uses the baked corner occlusion of the
// visible receiver. Optical paths attenuate the receiver's contribution
// with the same Fresnel, absorption and tint as any other surface light.
vec3 shadowFill(Surface hit,float travel) {
    if(scene.sky.w<.5 || scene.mode.w!=IN_AIR || fillLightStrength()<=0.)return vec3(0);
    float shade=hit.shade;
    if((hit.flags&DYNAMIC)!=0u && (hit.flags&(PARTICLE|GLASS|15u<<8))==0u && scene.environmentGain.w>0.)
        shade=.51+.24*hit.normal.y;
    if(shade<=0.)return vec3(0);
    float depth=1./(1.+.00042*travel*travel);
    float diffuse=shade*(.35+.65*shade)*(.92+.13*hit.normal.y);
    return vec3(.058,.066,.079)*(depth*diffuse*fillLightStrength());
}
bool handPixel(ivec2 pixel) {
    return all(greaterThanEqual(uvec2(pixel),scene.handRange&65535u))
        && all(lessThan(uvec2(pixel),scene.handRange>>16));
}
bool outline(vec3 p) {
    if (scene.selected.w==0) return false;
    vec3 delta=abs(p-scene.selected.xyz-vec3(.5));
    if (any(greaterThan(delta,vec3(.502)))) return false;
    return dot(step(vec3(.486),delta),vec3(1))>=2;
}
uvec4 primaryGuide(vec3 direct,vec3 response,uint packed) {
    if((packed&EDGE_BIT)!=0u) { direct*=.22; response*=.22; }
    if(any(isnan(direct)) || any(isinf(direct)))direct=vec3(0);
    if(any(isnan(response)) || any(isinf(response)))response=vec3(0);
    return guideData(clamp(direct,vec3(0),vec3(32)),clamp(response,vec3(0),vec3(1)));
}
