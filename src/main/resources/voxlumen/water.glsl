// World anchored surface caches. Keep extents in sync with WaterMap, WaterPass and WindSpectrum.
const int SIDE=32, AREA=1024, GRID=320, CELLS=102400, SUB=10;
const int WAKE_GRID=80, WAKE_CELLS=6400, WAKE_COUNT=409600;
const int WIND=192, LIGHT=192, LIGHT_CELLS=36864, LIGHT_SUB=6;
const int FOCUS=3*WIND/2;
const float DRY=-65536., STEP_HEIGHT=.43, ETA=1./1.333;
const uint WIND_ENABLED=1u, RIPPLES=2u, WATER_SUN=4u, LOCAL_WATER=8u;
const uint BOATS=16u, WATER_SCATTER=32u, NO_WORLD_ACTORS=64u, WAKES=128u;
const uint WATER_ENABLED=WIND_ENABLED|RIPPLES|WAKES;
struct Contact {
    vec4 site;      // grid XZ, waterline Y, kernel radius (body search radius for a hull)
    vec4 impulse;   // signed strength, direction XZ, immersion (0 for a spot)
    vec4 shape;     // heading XZ, half length and half beam
    vec4 motion;    // travel XZ, rise, turn in radians
};
layout(set=0,binding=12,std430) buffer WaterField {
    vec4 bands[3];
    vec4 waves[84];         // wave vector, phase and amplitude, 28 slots per band
    vec4 columns[1024];     // surface heights xy, previous slot + wind exposure zw
    uvec2 eventMasks[1024];
    Contact impulses[64];
    uint hullTiles[1024];
    vec4 hulls[64];         // center XZ and axis, half-extents and vertical range
    uvec2 wind[221184];     // three bands, full and long wavelengths within each
    uvec2 pair[409600];     // ping-pong height, velocity, wet thickness and aeration
    uvec2 surface[204800];  // slopes, elevation and velocity. Contact pass borrows this before normals.
    uint beam[73728];       // clear distance under the surface, sun visibility above it
    uint flux[73728];       // fixed point caustic irradiance
    vec2 shore[2048];       // depth and packed (wind exposure, sky visibility)
    uint photons[2*FOCUS*FOCUS*3]; // RGB counters at two depths, shared across sheets
    uint focus[2*FOCUS*FOCUS]; // filtered RGB irradiance
    ivec4 wakeInfo;         // map XZ origin, final state index, active page count
    ivec4 wakeBounds;       // inclusive minimum and maximum page XZ
    uint wakeHash[128];     // zero or physical page slot + 1
    uint wakeActive[64];
    ivec4 wakePage[64];     // page XZ, rounded waterline, four packed neighbours
    uint wakeReset[64];
    float wakeTops[4096];
    uvec4 wakeEvents[64];
    Contact wakeKicks[128];
    uvec2 wakeState[2*WAKE_COUNT];
    uint wakeTilt[WAKE_COUNT];
    uvec4 paths[];          // one water segment / scattering result per 4x4 group
} sea;

int wakeNeighbor(int slot,int direction) {
    return int((uint(sea.wakePage[slot].w)>>(8*direction))&255u)-1;
}

float causticStrength(){return float((scene.water.x>>8)&255u)*.01;}
float causticDispersion(){return float((scene.water.x>>16)&255u)*.01;}
int focusIndex(ivec2 p,int depth){
    // Even a grazing refracted ray on the deeper plane travels less than two periods.
    p=(p+2*FOCUS)%FOCUS;
    return (depth*FOCUS+p.y)*FOCUS+p.x;
}

bool inside(ivec2 p,int n){return all(greaterThanEqual(p,ivec2(0))) && all(lessThan(p,ivec2(n)));}
int columnIndex(ivec2 p){return p.y*SIDE+p.x;}
bool dryHull(vec3 p){
    if((scene.water.x&BOATS)==0u)return false;
    ivec2 c=ivec2(floor(p.xz+scene.tide.xy));
    if(!inside(c,SIDE))return false;
    uint mask=sea.hullTiles[columnIndex(c)];
    while(mask!=0u){
        int i=findLSB(mask)*2;
        mask&=mask-1u;
        vec4 axis=sea.hulls[i],extent=sea.hulls[i+1];
        vec2 v=p.xz-axis.xy;
        if(p.y>=extent.z && p.y<=extent.w && abs(dot(v,axis.zw))<=extent.x &&
                abs(dot(v,vec2(-axis.w,axis.z)))<=extent.y)return true;
    }
    return false;
}
bool frozen(ivec2 cell,int layer){return sea.columns[columnIndex(cell)][layer+2]<0.;}
int layerAt(ivec2 c,float y){
    if(scene.water.y==0u || !inside(c,SIDE))return -1;
    vec2 delta=abs(sea.columns[columnIndex(c)].xy-y);
    if(delta.x<STEP_HEIGHT)return 0;
    return delta.y<STEP_HEIGHT ? 1:-1;
}
int openLayer(ivec2 c,float y) {
    int j=layerAt(c,y);
    return j<0 || frozen(c,j)?-1:j;
}
int gridIndex(ivec2 p,int layer){return layer*CELLS+p.y*GRID+p.x;}
int sunIndex(ivec2 p,int layer){return layer*LIGHT_CELLS+p.y*LIGHT+p.x;}
vec3 sunlightDirection() {
    vec2 d=scene.waterSun.xz*ETA;
    return vec3(d.x,sqrt(max(.001,1.-dot(d,d))),d.y);
}
vec4 readField(uvec2 data){return vec4(unpackHalf2x16(data.x),unpackHalf2x16(data.y));}
vec4 windTexel(ivec2 p,int layer){
    p=ivec2(p.x>=WIND?p.x-WIND:p.x,p.y>=WIND?p.y-WIND:p.y);
    return readField(sea.wind[layer*WIND*WIND+p.y*WIND+p.x]);
}
vec4 windSample(vec2 q,int layer) {
    ivec2 a=ivec2(floor(q));vec2 f=fract(q);
    return mix(mix(windTexel(a,layer),windTexel(a+ivec2(1,0),layer),f.x),
               mix(windTexel(a+ivec2(0,1),layer),windTexel(a+1,layer),f.x),f.y);
}
// A projected pixel is long along the view and narrow across it. Approximate
// the angular average of a Gaussian filter instead of dropping an octave
// whenever the length alone exceeds a threshold.
vec4 windBand(vec2 relative,int layer,vec2 footprint) {
    vec4 band=sea.bands[layer];
    vec2 q=fract(relative*band.z+band.xy)*WIND;
    vec2 cycles=band.z*vec2(layer==0?11.:14.,layer==0?28.:34.);
    vec2 minor=footprint.x*cycles,major=footprint.y*cycles;
    vec2 weight=exp2(-2.37*minor*minor)*inversesqrt(1.+3.3*max(major*major-minor*minor,vec2(0)));
    if(weight.x<.005)return vec4(0);
    vec4 result=windSample(q,layer)*weight.y;
    if(weight.x-weight.y>.005)result+=windSample(q,layer+3)*(weight.x-weight.y);
    return result;
}
vec4 wakeTexel(ivec2 p,int layer){
    return readField(sea.surface[gridIndex(clamp(p,ivec2(0),ivec2(GRID-1)),layer)]);
}
vec4 matched(ivec2 p,int layer,ivec2 c,float y){
    p=clamp(p,ivec2(0),ivec2(GRID-1));
    if(any(notEqual(c,p/SUB))){
        int other=layerAt(p/SUB,y);
        if(other>=0)layer=other;
        else p=clamp(p,c*SUB,c*SUB+SUB-1);
    }
    return wakeTexel(p,layer);
}
vec4 wake(vec2 local,int layer){
    vec2 q=local*SUB-.5;ivec2 a=ivec2(floor(q));vec2 f=fract(q);
    if(scene.water.y>1u) {
        ivec2 c=ivec2(floor(local));
        float y=sea.columns[columnIndex(c)][layer];
        return mix(mix(matched(a,layer,c,y),matched(a+ivec2(1,0),layer,c,y),f.x),
                   mix(matched(a+ivec2(0,1),layer,c,y),matched(a+1,layer,c,y),f.x),f.y);
    }
    return mix(mix(wakeTexel(a,layer),wakeTexel(a+ivec2(1,0),layer),f.x),
               mix(wakeTexel(a+ivec2(0,1),layer),wakeTexel(a+1,layer),f.x),f.y);
}
int wakeSlot(ivec2 tile,ivec2 cell,float y){
    if(any(lessThan(tile,sea.wakeBounds.xy)) || any(greaterThan(tile,sea.wakeBounds.zw)))return -1;
    uint h=(uint(tile.x)*73856093u ^ uint(tile.y)*19349663u)&127u;
    for(int i=0;i<sea.wakeInfo.w;i++){
        int slot=int(sea.wakeHash[h])-1;
        if(slot<0)break;
        // Different sheets can share XZ. Test the actual column height.
        if(sea.wakePage[slot].xy==tile && abs(sea.wakeTops[slot*64+cell.y*8+cell.x]-y)<STEP_HEIGHT)
            return slot;
        h=(h+1u)&127u;
    }
    return -1;
}
// Follow the same links as the pressure solver. Extend the last valid
// sample at a bank rather than interpolating across dry land or ice.
int wakeTap(int slot,ivec2 p,ivec2 cell,float y){
    int adjacent=slot;
    ivec2 q=p;
    if(uint(q.x)>=uint(WAKE_GRID)){
        adjacent=wakeNeighbor(adjacent,int(q.x>=WAKE_GRID));
        q.x+=q.x<0?WAKE_GRID:-WAKE_GRID;
    }
    if(adjacent>=0 && uint(q.y)>=uint(WAKE_GRID)){
        adjacent=wakeNeighbor(adjacent,2+int(q.y>=WAKE_GRID));
        q.y+=q.y<0?WAKE_GRID:-WAKE_GRID;
    }
    if(adjacent<0 || abs(sea.wakeTops[adjacent*64+(q.y/SUB)*8+q.x/SUB]-y)>=STEP_HEIGHT){
        adjacent=slot;
        q=clamp(p,cell*SUB,cell*SUB+SUB-1);
    }
    return adjacent*WAKE_CELLS+q.y*WAKE_GRID+q.x;
}
vec4 distantWake(vec2 local,float y,out float foam){
    foam=0.;
    // Keep world coordinates integral even when the camera is at the border.
    ivec2 block=sea.wakeInfo.xy+ivec2(floor(local)),cell=block&7;
    int slot=wakeSlot(block>>3,cell,y);
    if(slot<0)return vec4(0);
    vec2 q=(vec2(cell)+fract(local))*SUB-.5;
    ivec2 a=ivec2(floor(q));
    vec2 f=fract(q);
    ivec4 taps=slot*WAKE_CELLS+a.y*WAKE_GRID+a.x+ivec4(0,1,WAKE_GRID,WAKE_GRID+1);
    if(!inside(a-cell*SUB,SUB-1))
        for(int i=0;i<4;i++)taps[i]=wakeTap(slot,a+ivec2(i&1,i>>1),cell,y);
    vec4 weights=vec4(1.-f.x,f.x,1.-f.x,f.x)*vec4(1.-f.y,1.-f.y,f.y,f.y);
    vec4 field=vec4(0);
    for(int i=0;i<4;i++){
        int index=taps[i];
        uvec2 state=sea.wakeState[sea.wakeInfo.z*WAKE_COUNT+index];
        field+=weights[i]*vec4(unpackHalf2x16(sea.wakeTilt[index]),unpackHalf2x16(state.x));
        foam+=weights[i]*unpackHalf2x16(state.y).y;
    }
    return field*(1.32*scene.interactionStrength);
}
float exposureAt(ivec2 c,float y){
    int j=layerAt(c,y);
    return j<0?0.:unpackHalf2x16(floatBitsToUint(sea.shore[columnIndex(c)+AREA*j].y)).x;
}
vec3 skyAt(ivec2 c,float y) {
    int j=layerAt(c,y);
    return j<0?vec3(0):shadowRGB(unpackHalf2x16(floatBitsToUint(sea.shore[columnIndex(c)+AREA*j].y)).y);
}
vec3 surfaceSky(vec2 local,float y){
    ivec2 p=ivec2(floor(local-.5));vec2 f=fract(local-.5);
    return mix(mix(skyAt(p,y),skyAt(p+ivec2(1,0),y),f.x),
               mix(skyAt(p+ivec2(0,1),y),skyAt(p+1,y),f.x),f.y);
}
float windExposure(vec2 q,float y){
    ivec2 a=ivec2(floor(q-.5));vec2 w=fract(q-.5);
    return mix(mix(exposureAt(a,y),exposureAt(a+ivec2(1,0),y),w.x),
               mix(exposureAt(a+ivec2(0,1),y),exposureAt(a+1,y),w.x),w.y);
}
float apron(vec2 local){
    // The window snaps in four-block increments, the blend must not.
    vec2 distanceToEye=abs(local-scene.tide.xy);
    return 1.-smoothstep(10.5,13.85,max(distanceToEye.x,distanceToEye.y));
}
vec3 waveNormal(vec3 geometric,vec3 d,vec2 field) {
    // Limit only the slope along the projected view. Abruptly switching to the
    // flat normal at grazing angles turns whole patches into identical mirrors.
    vec3 tilt=-sign(geometric.y)*vec3(field.x,0,field.y);
    tilt-=geometric*dot(geometric,tilt);
    tilt*=inversesqrt(1.+dot(tilt,tilt)/.36);
    float facing=max(.00001,-dot(d,geometric));
    vec3 tangent=d+geometric*facing;
    float along=dot(tangent,tilt);
    float extra=max(0.,along-.16*facing);
    float remove=extra*extra/(.14*facing+extra);
    return normalize(geometric+tilt-tangent*(remove/max(1e-6,dot(tangent,tangent))));
}
vec4 swellAt(vec2 relative,float exposure,vec2 footprint) {
    vec4 swell=windBand(relative,0,footprint);
    vec4 wind=windBand(relative+swell.xy*1.2,1,footprint);
    float gust=clamp(.87+4.55*swell.z,.39,1.38);
    return swell*(.055+.945*exposure)+wind*mix(.24,1.,exposure)*gust;
}
// Near-field slopes already contain the swell and the interaction wave. Only
// the sub-cell detail has to be evaluated per hit.
vec4 wavesAt(vec2 relative,float y,vec2 footprint,out float farFoam) {
    farFoam=0.;
    vec2 local=relative+scene.tide.xy;
    ivec2 cell=ivec2(floor(local));
    int layer=layerAt(cell,y);
    if(layer>=0 && frozen(cell,layer))return vec4(0);
    float localWeight=layer>=0 && (scene.water.x&(WIND_ENABLED|RIPPLES))!=0u?apron(local):0.;
    vec4 field=localWeight>0.?wake(local,layer)*localWeight:vec4(0);
    // The local cache can contain wind alone. Crossfade only the two
    // interaction fields, including their elevation, velocity and foam.
    float remote=(scene.water.x&RIPPLES)!=0u?1.-localWeight:1.;
    if(remote>0. && (scene.water.x&WAKES)!=0u){
        field+=remote*distantWake(local,y,farFoam);
        farFoam*=remote;
    }
    if((scene.water.x&WIND_ENABLED)!=0u){
        if(localWeight<1.)field+=swellAt(relative,.92,footprint)*((1.-localWeight)*scene.waveStrength);
        vec4 fine=windBand(relative+field.xy*.36,2,footprint);
        // Reflection doubles the angle of a normal perturbation. Filter the
        // sub-cell slopes over the reflected footprint without damping crests.
        float grazing=footprint.x/max(1e-6,footprint.y);
        float resolved=inversesqrt(1.+180.*footprint.y*footprint.y);
        fine.xy*=mix(.31,.84,smoothstep(.02,.68,grazing))*resolved;
        field+=fine*(clamp(.63+5.4*field.z,.21,1.24)*scene.waveStrength);
    }
    return vec4(clamp(field.xy,vec2(-.81),vec2(.81)),clamp(field.z,-.21,.21),field.w);
}
