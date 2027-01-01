// Descriptor ABI shared with Frame, View and Kernels. All sizes are in physical pixels.
struct Emitter { vec4 centerPower; vec3 color; uint tag; };
struct Strike { vec4 foot; vec3 crown; uint first; vec3 lower; uint end; };
layout(local_size_x=8,local_size_y=8) in;
layout(set=0,binding=1,std430) readonly buffer Scene {
    vec4 rightX, upY, forwardFar;
    vec4 oldRightX, oldUpY, oldForward; // oldForward.w = NGX reconstruction requested
    vec4 eyeDeltaValid;
    vec4 sun, sky;
    uvec4 dims;    // internal xy, output zw
    uvec4 mode;    // frame, path length, filter / samples / fire / lava / glass / exposure / RR / game dt, camera medium
    vec4 jitter;   // current xy and previous zw, in internal pixels
    vec4 selected;
    vec4 grading;  // Config.ToneMap, exposure gain, contrast and saturation (last three relative to 1)
    vec4 balance;  // linear RGB gain minus one, vibrance
    vec4 color;    // cosine minus one, sine of hue angle, shadows, highlights
    vec4 shadow;   // celestial radius, block face spread, point radius, PCF strength
    uvec4 water;   // flags, local sheets, wave state index, harmonics per band
    vec4 tide;     // camera XZ in the local grid, world Y, surface over the camera
    vec3 waterSun; // light-cache direction
    float interactionStrength;
    ivec2 scroll;  // movement of the grid in blocks
    float waterDt, waveStrength;
    uint effects;
    float mistGain, skyGain, airGain;
    vec4 opticsGain;
    vec4 materialGain;
    vec4 environmentGain;
    vec4 lens;          // defocus strength, manual inverse depth (0 for auto), aperture clipping, specular bounce limit
    vec4 ao;            // ambient occlusion strength and radius
    vec4 air;           // relative density, range, forward scattering, cloud shadow strength
    vec4 volumeLight;   // active sun or moon, local, lightning, underwater gain
    uvec4 volumeGrid;   // columns, rows, depth slices, base index after sky and active cloud maps
    vec4 highCloud;   // wind-relative upper xz, coverage, extinction (zero disables the layer)
    vec4 cloudProfile;// upper base, upper thickness, lower type, upper type
    vec4 fogOrigin;   // wind-relative XZ, inverse bank size and mode (0 off, 1 banks, 2 cloud sea)
    vec4 fogLayer;    // base Y, thickness, coverage, extinction scale
    uvec4 fogGrid;    // width, height, slices, first texel after the air grid
    vec4 orbit;       // cloud deck xz, ring revolutions, altitude blend (0..1) or End (-1)
    vec4 cloudOrigin; // periodic wind-relative eye xz, eye altitude, shadow strength
    vec4 cloudLayer;  // bottom, thickness, coverage, extinction
    vec4 cloudShape;  // frequency, octaves, map side, march steps
    uvec2 handRange; // x and y each pack a pair of 16-bit internal pixel bounds
    uint denseLighting;
    float lightCount;
    Emitter lights[64]; // tag packs instance, local cell and six exposed cube faces
    vec4 weather; // rain level, thunder level, wrapped seconds, nonempty precipitation radius
    ivec2 weatherOrigin;
    vec2 weatherOffset;
    uint columns[441]; // 21x21 vanilla precipitation type, block/sky light and relative height bounds
    float rainWaveTime; // follows the water simulation, including pause and wave speed
    uint strikeCount, strikeSignature;
    Strike strikes[4];
    uint splashes[441]; // xz offsets, signed height relative to eye block, age + 1
    float splashPartial;
    uint puddleRadius, puddleStart; // chunk radius and first vec4 after instances / strike trees
    uvec2 materials[64]; // LabPBR device address for each albedo view, zero when absent
    uvec4 lightGrid; // receiver table, light data and packed 16-bit index offsets in objects[]
    vec2 distantProjection; // m22, m32 in column-major order
    float seaLevel;
    uint distantMode; // 0 standard, 1 DH materials, 2/3 SG fallback, 4 SG materials
    uvec4 heights;   // LOD height buffer address, mask/max Y, resident level bits
    vec4 curve;      // signed radius, flat inner half-width, camera-to-anchor offset in XZ
    vec4 lodShift;   // xy raster offset, z inverse mesh height, w squared clear radius
    uvec4 shadows;   // optional device addresses of the caster TLAS and the receiver cell table
    uvec4 objects[]; // vertex buffer device address (lo,hi), opaque quad count, possible opaque light owners
} scene;

// Recover the local frame of the provider's curved terrain. Combining
// radius and the projected XZ before subtraction keeps low hills stable.
vec4 terrainFrame(vec3 p) {
    vec2 q=p.xz+scene.curve.zw;
    vec2 offset=q-clamp(q,vec2(-scene.curve.y),vec2(scene.curve.y));
    float r=length(offset);
    float axis=abs(scene.curve.x)+sign(scene.curve.x)*(p.y+scene.cloudOrigin.z-scene.seaLevel);
    if(scene.curve.x<0. && axis<0.) {
        r=length(q);
        for(int i=0;i<2;i++) {
            float edge=scene.curve.y*smoothstep(0.,.6,atan(r,-axis));
            offset=q-clamp(q,vec2(-edge),vec2(edge));
            r=length(offset);
        }
    }
    if(r<.001)return vec4(0,0,1,0);
    vec2 cs=normalize(vec2(axis,sign(scene.curve.x)*r));
    return vec4(offset/r,cs);
}
vec3 terrainRotate(vec3 v,vec4 basis) {
    float radial=dot(v.xz,basis.xy);
    v.xz+=basis.xy*(radial*(basis.z-1.)+v.y*basis.w);
    v.y=v.y*basis.z-radial*basis.w;
    return v;
}

// Kernels.pretestOpaque requires the ordered grid and a separate shadow
// TLAS. Omit the fixed-list fallbacks only in that shader.
uvec2 lightRange(vec3 p) {
#ifndef DENSE_OPEN_RR
    if(scene.lightGrid.x==0u)return uvec2(0,uint(scene.lightCount));
#endif
    vec3 phase=uintBitsToFloat(scene.objects[scene.lightGrid.x-1u].xyz);
    uvec3 section=uvec3(ivec3(floor((p+phase)/16.)))&uvec3(63,31,63);
    uint key=section.x|(section.y<<6)|(section.z<<11);
    uint span=scene.objects[scene.lightGrid.x+(key>>2)][key&3u];
    return uvec2(span>>8,span&255u);
}
int lightId(uvec2 range,int i) {
#ifndef DENSE_OPEN_RR
    if(scene.lightGrid.x==0u)return i;
#endif
    uint k=range.x+uint(i);
    uint pair=scene.objects[scene.lightGrid.z+(k>>3)][(k>>1)&3u];
    return int((pair>>((k&1u)*16u))&65535u);
}
Emitter lightAt(int id) {
#ifndef DENSE_OPEN_RR
    if(scene.lightGrid.x==0u)return scene.lights[id];
#endif
    uint start=scene.lightGrid.y+2u*uint(id);
    uvec4 extra=scene.objects[start+1u];
    return Emitter(uintBitsToFloat(scene.objects[start]),uintBitsToFloat(extra.xyz),extra.w);
}

// LightGrid.SCATTER_SIDE sections per axis. Each section starts with
// four emitter ID bit planes and has three masks per four-block cell.
const int SCATTER_SIDE=6;
uint scatterSection(ivec3 g) {
    return uint(g.x+SCATTER_SIDE*(g.y+SCATTER_SIDE*g.z))*(4u+3u*64u);
}

// Binding 9. Keep the cached sky at a fixed address as the cloud maps resize.
const ivec2 SKY_RES=ivec2(128,80);
// Share the horizon texels between 64 elevation intervals and 15 below it.
const float SKY_HORIZON=15.;
const int SKY_BASE=0, BEAM_BASE=SKY_RES.x*SKY_RES.y;
const int BEAM_COUNT=16, CLOUD_BASE=BEAM_BASE+BEAM_COUNT;

bool atmosphereEnabled() { return (scene.effects&1u)==0u; }
float fogDensity() { return 1.+scene.mistGain; }
float skySaturation() { return 1.+scene.skyGain; }
float airDensity() { return 1.+scene.airGain; }
float sunHalo() { return 1.+scene.opticsGain.x; }
float nightBrightness() { return 1.+scene.opticsGain.y; }
// Kernels.openDiffuseRr checks these invariants. Keep the same path
// integrator, including the additional samples for dynamic receivers.
#ifdef OPEN_RR
const bool OPEN_SKY_RR=true;
#else
const bool OPEN_SKY_RR=false;
#endif
uint filterQuality() { return OPEN_SKY_RR?2u:scene.mode.z&255u; }
#if defined(INTEGRATED_RR) || defined(INTEGRATED_NATIVE)
bool progressiveRendering() { return false; }
#else
bool progressiveRendering() { return (scene.effects&8u)!=0u; }
#endif
bool spectatorView() { return (scene.effects&4u)!=0u; }
bool frozenScene() { return (scene.effects&(1u<<21))!=0u; }
bool vanillaWater() { return (scene.effects&(1u<<14))!=0u; }
bool spatialGI() { return (scene.effects&(1u<<19))!=0u; }
float lensFlare() { return 1.+scene.opticsGain.z; }
float bloomStrength() { return 1.+scene.opticsGain.w; }
float oreGlow() { return 1.+scene.materialGain.x; }
float particleGlow() { return 1.+scene.materialGain.y; }
float portalGlow() { return 1.+scene.materialGain.z; }
float glassTintStrength() { return 1.+scene.materialGain.w; }
// Signed percentage offset in bits 22..29. All-zero headers retain full strength.
float scatteringGain() { return 1.+float(bitfieldExtract(int(scene.effects),22,8))*.01; }
float fillLightStrength() { return 1.+scene.environmentGain.z; }
float endSkyDetail() { return 1.+scene.environmentGain.x; }
float endDragonDarkening() { return scene.environmentGain.y; }

// A ray query miss only proves that the uploaded part of the world was
// clear. Under a roof, verify that the ray can reach an actual sky column
// before its end. Each 16x16 column tests all crossed vertical sections
// with one bit mask. The outdoor path never reads this optional table.
bool reachesSky(vec3 p,vec3 d,float limit) {
#ifdef INTEGRATED_NATIVE
    return true; // Kernels only selects this variant without a sky occlusion grid.
#endif
    if(OPEN_SKY_RR || scene.environmentGain.w==0.)return true;
    uint start=uint(scene.environmentGain.w)-1u;
    vec4 grid=uintBitsToFloat(scene.objects[start]);
    vec3 origin=grid.xyz+p;
    ivec2 cell=ivec2(floor(origin.xz/16.));
    ivec2 stepDir=ivec2(sign(d.xz));
    vec2 stride=16./max(abs(d.xz),vec2(1e-7));
    vec2 stop=(vec2(cell)+step(vec2(0),d.xz)-origin.xz/16.)*vec2(stepDir)*stride;
    stop=mix(stop,vec2(1e20),equal(stepDir,ivec2(0)));
    float from=origin.y;
    bool exposed=false;
    for(int j=0;j<42;j++) {
        if(any(greaterThanEqual(uvec2(cell),uvec2(grid.w))))return j==0 || exposed;
        uvec4 col=scene.objects[start+1u+uint(cell.y)*uint(grid.w)+uint(cell.x)];
        float last=min(limit,min(stop.x,stop.y));
        float to=origin.y+d.y*last;
        // One shaft can put the lowest sky source far below a cliff in the
        // same chunk. Keep checking pending sections up to the far rim.
        float floorY=uintBitsToFloat(col.y);
        float roof=max(floorY,uintBitsToFloat(col.z));
        float lo=min(from,to),hi=max(from,to);
        if(from>=roof)return true;
        int a=int(clamp(floor(lo/16.),0.,31.));
        int b=int(clamp(floor(min(hi,roof)/16.),0.,31.));
        if((col.x&(0xffffffffu<<a)&(0xffffffffu>>(31-b)))!=0u)return false;
        if(hi>=roof)return true;
        exposed=exposed || hi>=floorY;
        if(last>=limit)return exposed;
        from=to;
        if(stop.x<stop.y) {cell.x+=stepDir.x;stop.x+=stride.x;}
        else {cell.y+=stepDir.y;stop.y+=stride.y;}
    }
    return false;
}

float cloudCeiling() {
    return scene.highCloud.w>0. ? scene.cloudProfile.x+scene.cloudProfile.y : scene.cloudLayer.x+scene.cloudLayer.y;
}

const uint SKY_BIT=1u<<24, MOVING_BIT=1u<<25, EDGE_BIT=1u<<26, HAND_BIT=1u<<27, SPEC_BIT=1u<<28;
const uint CACHE_TILES=1u<<11, CACHE_REUSE=1u<<12, CACHE_SEED=1u<<13;
const uint RR_MODE_BIT=1u<<22;
bool usesNrd() { return (scene.mode.z&255u)>=3u && (scene.mode.z&RR_MODE_BIT)==0u; }
const uint VANILLA_FIRE=1u<<14, VANILLA_LAVA=1u<<15;
// Top three bits: 0 = regular normal, 1..6 = direction + local light.
// 7 marks pending local shading in trace, or an unstable light in history.
const uint LOCAL_MASK=7u<<29;
// Negative values in the noisy visibility lane never participate in PCF.
const float ICE_SAMPLE=-2., WATERFALL_SAMPLE=-3.;
const uint IN_AIR=0u, IN_WATER=1u, IN_ICE=2u, IN_GLASS=3u; // CameraMedium ordinals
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
// A staggered grid samples near-horizontal shafts between neighboring rows.
// Fade to the regular grid away from grazing light, without resizing history.
float airStagger() {
    if(scene.volumeLight.x==0. || scene.sky.w==0.)return 0.;
    vec3 l=scene.sun.xyz;
    float x=abs(dot(l,scene.rightX.xyz)),y=abs(dot(l,scene.upY.xyz));
    float forward=abs(dot(l,scene.forwardFar.xyz));
    // Bound the slope across the viewport so all affected rays reconstruct
    // along X. A turn toward the light fades out the shift continuously.
    float along=(x-forward*scene.rightX.w)/scene.rightX.w*float(scene.volumeGrid.x);
    float across=(y+forward*scene.upY.w)/scene.upY.w*float(scene.volumeGrid.y);
    return smoothstep(1.,8.,along)*(1.-smoothstep(.10,.17,across/max(1.,along)));
}
float airOffset(int x,float stagger) {
    return ((x&1)==0?.25:-.25)*stagger;
}

bool stationaryCamera() {
    return scene.eyeDeltaValid.w>0 && all(equal(scene.eyeDeltaValid.xyz,vec3(0))) &&
        all(equal(scene.rightX,scene.oldRightX)) && all(equal(scene.upY,scene.oldUpY)) &&
        all(equal(scene.forwardFar.xyz,scene.oldForward.xyz));
}
// Axis-aligned static faces need only six normal codes. Use the remaining
// bits for a separate local irradiance estimate in both noisy and history.
// Only the change detector reads this RGB6/7/6 value; scene RGB stays FP16.
bool axisAligned(uint flags) {
    uint n=flags&0xffffffu;
    return n==127u || n==129u || n==(127u<<8) || n==(129u<<8) || n==(127u<<16) || n==(129u<<16);
}
uint withLight(uint flags,vec3 n,vec3 light) {
    float peak=max(light.r,max(light.g,light.b));
    if(peak<.00006) return flags&~LOCAL_MASK;
    uint direction=uint(abs(n.x)>.5 ? (n.x>0?1:2) : abs(n.y)>.5 ? (n.y>0?3:4) : (n.z>0?5:6));
    // The exponent is shared across channels.
    int exponent=clamp(int(floor(log2(peak)))+1,-14,16);
    uvec3 code=uvec3(round(clamp(light*exp2(-float(exponent)),0,1)*vec3(63,127,63)));
    return (direction<<29)|(flags&EDGE_BIT)|code.r|(code.g<<6)|(code.b<<13)|(uint(exponent+14)<<19);
}
vec3 lightOf(uint flags) {
    if((flags&LOCAL_MASK)==0u || (flags&LOCAL_MASK)==LOCAL_MASK) return vec3(0);
    return vec3(flags&63u,(flags>>6)&127u,(flags>>13)&63u)*(1/vec3(63,127,63))*exp2(float((flags>>19)&31u)-14);
}
uint geometryOf(uint flags) {
    if((flags&LOCAL_MASK)==0u || (flags&LOCAL_MASK)==LOCAL_MASK) return flags&~LOCAL_MASK;
    const uint normals[7]=uint[](0u,127u,129u,127u<<8,129u<<8,127u<<16,129u<<16);
    return normals[flags>>29]|(flags&EDGE_BIT);
}
uint encodeNormal(vec3 n) { return packSnorm4x8(vec4(n,0)) & 0xffffffu; }
vec3 normalOf(uint packed) { return unpackSnorm4x8(packed).xyz; }

// Only the RR water guide uses this layout. A small change in slope can
// move a reflection several output pixels at 8 bits per normal component.
// Octahedral encoding uses the same 24 bits and represents flat water exactly.
vec2 foldWaterNormal(vec2 v) {
    return (1.-abs(v.yx))*mix(vec2(-1),vec2(1),greaterThanEqual(v,vec2(0)));
}
uint encodeWaterNormal(vec3 n) {
    vec2 uv=n.xz/dot(abs(n),vec3(1));
    if(n.y<0.)uv=foldWaterNormal(uv);
    uvec2 q=uvec2(round(uv*2047.)+2047.);
    return q.x|(q.y<<12);
}
vec3 waterNormalOf(uint code) {
    vec2 uv=vec2(code&4095u,(code>>12)&4095u)/2047.-1.;
    vec3 n=vec3(uv.x,1.-abs(uv.x)-abs(uv.y),uv.y);
    if(n.y<0.)n.xz=foldWaterNormal(uv);
    return n;
}
uvec4 encodeSample(Sample a) {
    return uvec4(packHalf2x16(a.rgb.rg),packHalf2x16(vec2(a.rgb.b,a.age)),floatBitsToUint(a.depth),a.packed);
}
Sample decodeSample(uvec4 a) {
    vec2 ba=unpackHalf2x16(a.y);
    return Sample(vec3(unpackHalf2x16(a.x),ba.x),ba.y,uintBitsToFloat(a.z),a.w);
}
float luma(vec3 c) { return dot(c,vec3(.2126,.7152,.0722)); }
// Guide.w is nonnegative irradiance for PCF. A water segment is integrated
// separately and can instead carry a tagged path without touching LOCAL_MASK.
const uint WET_GUIDE=1u<<31, WATER_SURFACE=1u<<30;
// Far above any scene irradiance or pane distance. The low 22 bits carry
// flame depth (fp16) and rise speed in 1/32 blocks per second for NGX only.
const uint FIRE_GUIDE=0x7f000000u;
// The first 24 blocks retain the scattering pass's 1/512-block resolution.
// Longer transmitted rays use spare codes above 24 * 512, starting at half
// 0x4e00 (24.0) and keeping eight mantissa bits. Never spill into throughput.
const uint WET_SCATTER_LIMIT=24u*512u;
uint waterGuide(vec2 segment,bool surface,float velocity) {
    uint len=uint(round(clamp(segment.x,0.,24.)*512.));
    if(segment.x>24.) {
        uint bits=packHalf2x16(vec2(min(segment.x,65000.),0.));
        len=WET_SCATTER_LIMIT+((bits-0x4e00u+2u)>>2);
    }
    uint weight=uint(round(clamp(segment.y,0.,1.)*255.));
    uint speed=packSnorm4x8(vec4(velocity*.4,0,0,0))&255u;
    return WET_GUIDE|(surface?WATER_SURFACE:0u)|(speed<<22)|(weight<<14)|len;
}
float transmittedLength(uint tag) {
    uint code=tag&16383u;
    return code<=WET_SCATTER_LIMIT ? float(code)/512. :
            unpackHalf2x16(0x4e00u+((code-WET_SCATTER_LIMIT)<<2)).x;
}
float verticalSpeed(uint tag){
    return (tag&(WET_GUIDE|WATER_SURFACE))==(WET_GUIDE|WATER_SURFACE)
        ? unpackSnorm4x8(tag>>22).x*2.5:0.;
}
bool usePcf() { return scene.shadow.w>0; }
// Fade in both the wider filter and its matching sample pattern. Only
// the nine-ray budget covers three complete rings of three directions.
float wideRrSun() { return smoothstep(.039,.051,scene.shadow.x)*smoothstep(.65,.95,clamp(scene.shadow.w,0.,1.)); }
// PCF taps and the water cache each have one FP16 visibility word. Leave
// neutral shadows exactly as before, including the negative non-PCF tags.
// For colored transmission the 16,383 finite half values above 1 fit a
// 25x25x25 RGB grid. Quantize in sqrt space to preserve dark stained panes.
float shadowCode(vec3 v) {
    if(all(equal(v,v.xxx)))return v.x;
    uvec3 c=uvec3(round(sqrt(clamp(v,0.,1.))*24.));
    return unpackHalf2x16(0x3c01u+c.x*625u+c.y*25u+c.z).x;
}
vec3 shadowRGB(float code) {
    if(code<=1.)return vec3(code);
    uint k=packHalf2x16(vec2(code,0.))-0x3c01u;
    vec3 c=vec3(k/625u,k/25u%25u,k%25u)*(1./24.);
    return c*c;
}
// RR uses zero for ordinary dry receivers without a filter. Remap neutral
// visibility to [.5,1] and leave the tagged colored values in (1,65504].
// Positive transmission distances belong to SPEC_BIT, reflections are negative.
float rrSunCode(vec3 v) {
    float code=shadowCode(v);
    return code<=1. ? .5+.5*code : code;
}
vec3 rrSunRGB(float code) {
    return code<=1. ? vec3(2.*code-1.) : shadowRGB(code);
}
// Radius is continuous. Only the number of rays is discrete.
uint shadowBudget() {
    if(OPEN_SKY_RR)return 1u;
    return scene.shadow.x<=0 ? 0u : scene.shadow.x<=.018 ? 1u : scene.shadow.x<=.039 ? 2u : 3u;
}
// A temporal sample costs one ray at every distance. Wide settings keep
// the same point disk out to the emitter cutoff. Both visibility proofs
// must enclose every reachable disk, including cells straddling the cutoff.
float localDiskRange() { return shadowBudget()>=2u ? 15. : 7.; }
bool inEnd() { return scene.orbit.w<0.; }
// Interpret the fight control as perceived dimming. A linear multiplier
// in HDR nearly disappears under the display curve. Keep a little starlight
// at the strongest setting, and leave crystals and block emitters alone.
float endStarlight() {
    float f=1.-endDragonDarkening();
    return .04+.96*f*f*f;
}
float endLightScale() { return 1.15*endStarlight(); }
vec3 endSkyFilter() {
    return endStarlight()*(vec3(1)+vec3(.12,-1.12,.90)*endDragonDarkening());
}
// Even at zero local haze, keep a thin upper atmosphere. The old preset
// shipped with no air volume, and should still have a clear daytime sky.
float molecularDensity() { return .38+.62*airDensity(); }
// Optical depth of a clear vertical column. The curvature correction keeps
// the slant path finite near the horizon; include refraction at the limb.
vec3 solarBeam(float elevation) {
    float h=max(0.,elevation);
    float mass=1./(h+.026*exp(-18.*h));
    float density=atmosphereEnabled()?molecularDensity():1.;
    return exp(-vec3(.059,.137,.267)*(max(0.,mass-1.)*density));
}
vec3 sunEnergy() {
    if(inEnd()) return vec3(.56,.45,.84)*endLightScale();
    float h=scene.sun.y;
    // Ground illumination changes sides at the horizon. Fade out before the switch.
    // Low moonlight crosses a long atmospheric column. Fade it in after
    // sunset so west-facing shadowed surfaces do not abruptly turn blue.
    if(h<=0) return vec3(.040,.053,.076)*(nightBrightness()*smoothstep(.105,.32,-h));
    vec3 sunlight=vec3(2.4,2.19,1.85)*solarBeam(h+.012);
    return sunlight*smoothstep(0,.105,h);
}
bool sameSurface(Sample a, Sample b, float expected) {
    if (((a.packed^b.packed)&(SKY_BIT|MOVING_BIT|EDGE_BIT|HAND_BIT|SPEC_BIT))!=0u) return false;
    if ((a.packed&SKY_BIT)!=0u) return true;
    return abs(expected-b.depth)<max(.045,.024*expected) && dot(normalOf(geometryOf(a.packed)),normalOf(geometryOf(b.packed)))>.87;
}

// Radiance = deterministic direct term + indirect irradiance * material response.
// Keep primary textures, shadows and emissive detail outside the temporal filter.
vec3 primaryRadiance(vec3 direct,uint packed) {
    if((packed&EDGE_BIT)!=0u)direct*=.22;
    if(any(isnan(direct)) || any(isinf(direct)))return vec3(0);
    return clamp(direct,vec3(0),vec3(32));
}
uvec4 guideData(vec3 direct,vec3 response) {
    return uvec4(packHalf2x16(direct.rg),packHalf2x16(vec2(direct.b,response.r)),packHalf2x16(response.gb),0u);
}

// Fixed-point R2 rotation. Integer wrap keeps the fractional part exact even
// when a long progressive render has passed the short real-time sequence.
vec2 pathPhase(uint ordinal) {
    return vec2((ordinal*uvec2(3242174889u,2447445435u))>>8u)*(1./16777216.);
}
