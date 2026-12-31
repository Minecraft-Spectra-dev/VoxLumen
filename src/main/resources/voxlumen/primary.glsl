// Both sentinels are outside the encoding of a normal and its surface flags.
const uint AIR_PRIMARY=1u<<20, SHORE=1u<<21;
const uint RETRY_PRIMARY=0xffffffffu, WATER_HIT=0xfffffffeu;
// A primary ray aimed through the waterline can hit it before the normal
// self-intersection bias. Keep the bias when looking away from the interface.
float cameraMinT(vec3 ray) {
    if((scene.water.x&LOCAL_WATER)==0u || !((scene.mode.w==IN_AIR && ray.y<0.) ||
            (scene.mode.w==IN_WATER && ray.y>0.)))return BIAS;
    ivec2 cell=ivec2(floor(scene.tide.xy));
    int layer=openLayer(cell,scene.tide.z);
    if(layer<0)return BIAS;
    float delta=sea.columns[columnIndex(cell)][layer]-scene.tide.z;
    return abs(delta)<=BIAS && delta*ray.y>=0.?0.:BIAS;
}
// A zero corner weight is valid terrain. Select receivers by material only.
// Fruit is emissive, but its leaves receive the same fill as a bare vine.
uint ambientPath(Surface hit) {
    if(aoStrength()==0. || scene.mode.y<2u || scene.mode.w!=IN_AIR || scene.sky.w<.5 ||
       (hit.flags&(DYNAMIC|HAND|GLASS|METAL|PARTICLE|LAVA))!=0u ||
       ((hit.flags&(15u<<8))!=0u && !vineLight(hit.flags)) ||
       hit.lab.g>=230. || (hit.flags&PORTAL_KIND)==NETHER_PORTAL)return 0u;
    return PATH_RTAO;
}
// Keep baked fill for single-segment, reflected and refracted views.
vec3 shadowFill(Surface hit,float travel) {
    // A point at the center of the stem cannot light its outward faces.
    // Approximate the nearby flame's diffuse spill on plain wooden handles.
    if((scene.mode.z&VANILLA_FIRE)!=0u && (hit.flags&(GLASS|BERRIES))==TORCH && hit.lab.r<0.) {
        float level=float((hit.flags>>8)&15u)/15.;
        float wood=1.-smoothstep(.41,.70,max(hit.base.r,max(hit.base.g,hit.base.b)));
        return vec3(.28,.17,.08)*(wood*level*level);
    }
    bool submergedCave=scene.mode.w==IN_WATER && scene.environmentGain.w>0.;
    if(scene.sky.w<.5 || (scene.mode.w!=IN_AIR && !submergedCave) || fillLightStrength()<=0.)return vec3(0);
    float shade=hit.shade;
    if((hit.flags&DYNAMIC)!=0u && (hit.flags&(PARTICLE|GLASS|15u<<8))==0u && scene.environmentGain.w>0.)
        shade=.51+.24*hit.normal.y;
    if(shade<=0.)return vec3(0);
    float depth=1./(1.+.00042*travel*travel);
    float diffuse=shade*(.35+.65*shade)*(.92+.13*hit.normal.y);
    return vec3(.058,.066,.079)*(depth*diffuse*fillLightStrength());
}
// Reuse the fourth component of the shore hand-off for the sprite mask.
// The ordinary path keeps full precision and its original buffer layout.
vec4 waterMaterial(Surface hit) {
    float lighting=vanillaWater()?uintBitsToFloat(packHalf2x16(vec2(hit.skyAccess,hit.shade))):hit.skyAccess;
    return vec4(hit.base,lighting);
}
bool openSurface(Surface hit) {
    // A single air-to-water interface. Leave joins, ice and lit materials
    // to the original path, including unusual geometry from resource packs.
    return (hit.flags&(GLASS|WATER|DYNAMIC|METAL|ICE|SEALED|GLASS_JOIN|(15u<<8)))==(GLASS|WATER)
        && hit.normal.y>.72 && !hit.animated;
}
vec3 reflectionLighting(Surface hit,vec3 lit,float travel) {
    // A reflected cave ceiling cannot illuminate a dark pool merely
    // because its normal points into the sky environment.
    float access=scene.sky.w>.5 ? skyReach(hit.skyAccess) : 1.;
    if(access>0.)lit+=skyLight(hit.normal,false)*(access*(.06+.18*max(hit.normal.y,0)));
    return lit+shadowFill(hit,travel);
}
vec3 reflectedResponse(Surface hit,vec3 ray) {
    // A terminal conductor has no further specular ray.
    return hit.lab.g>=230.?labFresnel(hit,ray)*hit.ao:labResponse(hit,ray);
}
vec3 reflectedDiffuse(Surface hit,vec3 lit,float travel,vec3 ray) {
    return emitted(hit)+reflectedResponse(hit,ray)*reflectionLighting(hit,lit,travel);
}
vec3 transmittedRay(vec3 d,vec3 n,inout vec3 optical,float eta) {
    vec3 r=refract(d,optical,eta);
    if(dot(r,n)>0) {optical=n;r=refract(d,n,eta);}
    return r;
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
    if((packed&EDGE_BIT)!=0u)response*=.22;
    if(any(isnan(response)) || any(isinf(response)))response=vec3(0);
    return guideData(primaryRadiance(direct,packed),clamp(response,vec3(0),vec3(1)));
}
