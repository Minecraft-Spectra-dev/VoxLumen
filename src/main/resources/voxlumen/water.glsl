// World anchored surface caches. Keep extents in sync with WaterMap, WaterPass and WindSpectrum.
const int SIDE=32, AREA=1024, GRID=320, CELLS=102400, SUB=10;
const int WIND=192, LIGHT=192, LIGHT_CELLS=36864, LIGHT_SUB=6;
const float DRY=-65536., STEP_HEIGHT=.43, ETA=1./1.333;
const uint WATER_ENABLED=1u, RIPPLES=2u, WATER_SUN=4u, LOCAL_WATER=8u;
layout(set=0,binding=12,std430) buffer WaterField {
    vec4 bands[3];
    vec4 waves[84];         // wave vector, phase and amplitude, 28 slots per band
    vec4 columns[1024];     // surface heights xy, previous slot + wind exposure zw
    uvec2 eventMasks[1024];
    vec4 impulses[128];
    uvec2 wind[110592];     // three bands, slope xy + height and vertical velocity
    uint pair[409600];      // two time levels x two sheets of (height, vertical velocity)
    uvec2 surface[204800];  // slopes, elevation and velocity
    uint beam[73728];       // clear distance under the surface, sun visibility above it
    uint flux[73728];       // fixed point caustic irradiance
    vec2 shore[2048];       // depth and packed (wind exposure, sky visibility)
    uvec4 paths[];          // one water segment / scattering result per 4x4 group
} sea;

bool inside(ivec2 p,int n){return all(greaterThanEqual(p,ivec2(0))) && all(lessThan(p,ivec2(n)));}
int columnIndex(ivec2 p){return p.y*SIDE+p.x;}
bool frozen(ivec2 cell,int layer){return sea.columns[columnIndex(cell)][layer+2]<0.;}
int layerAt(ivec2 c,float y){
    if(scene.water.y==0u || !inside(c,SIDE))return -1;
    vec2 delta=abs(sea.columns[columnIndex(c)].xy-y);
    if(delta.x<STEP_HEIGHT)return 0;
    return delta.y<STEP_HEIGHT ? 1:-1;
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
vec4 windBand(vec2 relative,int layer) {
    vec4 band=sea.bands[layer];
    vec2 q=fract(relative*band.z+band.xy)*WIND;
    ivec2 a=ivec2(floor(q));vec2 f=fract(q);
    return mix(mix(windTexel(a,layer),windTexel(a+ivec2(1,0),layer),f.x),
               mix(windTexel(a+ivec2(0,1),layer),windTexel(a+1,layer),f.x),f.y);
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
float exposureAt(ivec2 c,float y){
    int j=layerAt(c,y);
    return j<0?0.:unpackHalf2x16(floatBitsToUint(sea.shore[columnIndex(c)+AREA*j].y)).x;
}
float skyAt(ivec2 c,float y) {
    int j=layerAt(c,y);
    return j<0?0.:unpackHalf2x16(floatBitsToUint(sea.shore[columnIndex(c)+AREA*j].y)).y;
}
float surfaceSky(vec2 local,float y){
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
vec4 swellAt(vec2 relative,float exposure,float footprint) {
    vec4 swell=windBand(relative,0);
    float width=1.-smoothstep(.12,.65,footprint);
    vec4 wind=width>0.?windBand(relative+swell.xy*1.2,1):vec4(0);
    float gust=clamp(.87+4.55*swell.z,.39,1.38);
    return swell*(.055+.945*exposure)+wind*mix(.24,1.,exposure)*gust*width;
}
// Near-field slopes already contain the swell and the interaction wave. Only
// the sub-cell detail has to be evaluated per hit.
vec4 wavesAt(vec2 relative,float y,float footprint) {
    vec2 local=relative+scene.tide.xy;
    int layer=layerAt(ivec2(floor(local)),y);
    vec4 field=layer>=0?wake(local,layer):swellAt(relative,.92,footprint);
    float shortWeight=1.-smoothstep(.014,.095,footprint);
    if(shortWeight>0.) {
        vec4 fine=windBand(relative+field.xy*.36,2);
        field+=fine*clamp(.63+5.4*field.z,.21,1.24)*shortWeight;
    }
    field*=scene.waveStrength;
    return vec4(clamp(field.xy,vec2(-.81),vec2(.81)),clamp(field.z,-.21,.21),field.w);
}
