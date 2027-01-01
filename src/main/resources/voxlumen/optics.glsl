// One representative path per 4x4 group of internal pixels. The same allocation holds
// input and output; each integration invocation owns exactly one entry.
// Absorption and out-scattering per block, shared by camera and sun paths.
const vec3 extinction=vec3(.282,.144,.104);
const int REDUCTION=4;
ivec2 volumeSize(){return (ivec2(scene.dims.xy)+REDUCTION-1)/REDUCTION;}
uint pathIndex(ivec2 p){return uint(p.y*volumeSize().x+p.x);}
bool representative(ivec2 pixel){
    return all(equal(pixel,min((pixel/REDUCTION)*REDUCTION+REDUCTION/2,ivec2(scene.dims.xy)-1)));
}
uvec4 encodeWaterPath(vec3 o,vec3 d,float len,float top){
    return uvec4(packHalf2x16(o.xy),packHalf2x16(vec2(o.z,top)),packHalf2x16(d.xy),packHalf2x16(vec2(d.z,len)));
}
vec3 extinctionOver(float distanceM){return exp(-extinction*max(0.,distanceM));}
// Submerged cameras never set CACHE_TILES. Match the native adaptive
// sampling contract here, including Frame.NO_ADAPTIVE and camera cuts.
bool adaptiveWater() {
#ifdef INTEGRATED_RR
    return false;
#endif
    return (scene.effects&2u)==0u && !progressiveRendering() && scene.eyeDeltaValid.w>0. &&
           scene.oldForward.w==0. && all(equal(scene.dims.xy,scene.dims.zw)) &&
           scene.mode.y>1u && (scene.mode.z&(RR_MODE_BIT|255u))==2u;
}
// Distance where the least-attenuated water channel drops below the visibility floor.
float waterHorizon(vec3 throughput){
    if(!adaptiveWater())return scene.forwardFar.w;
    float peak=max(throughput.r,max(throughput.g,throughput.b));
    if(peak<=.003)return 0.;
    return min(scene.forwardFar.w,log(peak*(1./.003))/extinction.b);
}
float sunStrength(){
    return scene.sun.w*scene.sun.w;
}
// RGB stores sunlight above water, alpha flags potential dye below the surface.
vec4 lightTap(ivec2 p,float top,float t,vec2 q,vec3 plane) {
    if(!inside(p,LIGHT))return vec4(0);
    int j=layerAt(p/LIGHT_SUB,top);
    if(j<0)return vec4(0);
    int id=sunIndex(p,j);
    // The cached rays are parallel but start at different water-surface points.
    // Intersect each ray with the receiver plane BEFORE filtering visibility.
    // Comparing all four depths to t makes a vertical wall shadow itself in bands.
    vec2 offset=(vec2(p)-q)/float(LIGHT_SUB);
    float receiver=t+dot(offset,plane.xz)+(sea.columns[columnIndex(p/LIGHT_SUB)][j]-top)*plane.y;
    vec2 beam=unpackHalf2x16(sea.beam[id]);
    vec3 vis=shadowRGB(beam.y)*smoothstep(-.018,.006,abs(beam.x)-max(0.,receiver));
    if(causticStrength()>0. && !frozen(p/LIGHT_SUB,j)) {
        float caustic=clamp(float(sea.flux[id])/1024.,.18,4.25);
        vis*=mix(1.,caustic,causticStrength()*smoothstep(.18,2.9,t)*(1.-smoothstep(10.,25.,t)));
    }
    return vec4(vis,beam.x<0.?1.:0.);
}
vec4 sunAccess(vec2 local,float top,float t,vec3 plane) {
    vec2 q=local*LIGHT_SUB-.5;
    ivec2 a=ivec2(floor(q));vec2 f=fract(q);
    f=mix(smoothstep(vec2(.4),vec2(.6),f),f,clamp(scene.shadow.w,0.,1.));
    return mix(mix(lightTap(a,top,t,q,plane),lightTap(a+ivec2(1,0),top,t,q,plane),f.x),
               mix(lightTap(a+ivec2(0,1),top,t,q,plane),lightTap(a+1,top,t,q,plane),f.x),f.y);
}

// Shared by underwater receivers and the path through the medium.
vec3 irradianceTap(ivec2 p,int depth){
    uint rgb=sea.focus[focusIndex(p,depth)];
    return vec3((uvec3(rgb)>>uvec3(0,10,20))&1023u)/128.;
}
vec3 focusAt(vec2 q,int depth){
    ivec2 p=ivec2(floor(q));vec2 f=fract(q);
    return mix(mix(irradianceTap(p,depth),irradianceTap(p+ivec2(1,0),depth),f.x),
               mix(irradianceTap(p+ivec2(0,1),depth),irradianceTap(p+1,depth),f.x),f.y);
}
vec3 caustics(vec2 local,float top,float depth,vec3 beam,float distanceToEye,float fade){
    // The footprint needs some distance from the interface to converge.
    // Keep the mean flux as the shallow receiver approaches the surface.
    float weight=fade*smoothstep(.12,1.42,depth)*(1.-smoothstep(3.,10.,depth));
    // Integer turns keep the rotated projection continuous across band wraps.
    vec3 band=sea.bands[1].xyz;
    float footprint=2.*scene.upY.w*distanceToEye*band.z*4.8*FOCUS/float(scene.dims.y);
    weight*=1.-smoothstep(.7,2.5,footprint);
    if(weight<=0.)return vec3(1);
    int layer=openLayer(ivec2(floor(local)),top);
    if(layer<0)return vec3(1);
    // Undo the large-wave deflection before looking up the fine-wave field.
    // This is the submerged hit projected towards the sun, independent of view direction.
    vec4 wave=wake(local,layer);
    vec3 n=normalize(vec3(-wave.x,1.,-wave.y));
    vec3 ray=refract(-scene.waterSun,n,ETA);
    float span=min(depth,3.);
    vec2 shift=ray.xz*((span+wave.z)/max(.28,-ray.y))+beam.xz*(span/beam.y);
    vec2 warp=wave.xy*inversesqrt(1.+dot(wave.xy,wave.xy)/.012);
    vec2 entry=local-scene.tide.xy-shift;
    // Fragments of the much broader wind band displace the capillary folds.
    // Use integer wind periods here too, including at negative coordinates.
    vec4 wind=windSample(fract(entry*band.z+band.xy)*WIND,4);
    vec2 uv=(entry-.82*warp+1.68*wind.xy)*band.z+band.xy;
    vec3 swell=sea.bands[0].xyz;
    vec2 drift=windSample(fract(entry*swell.z+swell.xy)*WIND,0).xy;
    // Orthogonal integer axes keep the projected cells round and periodic.
    vec2 q=fract(mat2(4.,2.,-2.,4.)*uv+drift*.54)*FOCUS-.5;
    float blend=smoothstep(.9,2.4,depth);
    vec3 focus=blend<1.?focusAt(q,0):vec3(0);
    if(blend>0.)focus=mix(focus,focusAt(q,1),blend);
    float gust=smoothstep(-.013,.009,wind.z);
    return mix(vec3(1),focus,causticStrength()*weight*(.53+.47*gust));
}
