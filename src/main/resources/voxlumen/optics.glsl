// One representative path per 4x4 group of internal pixels. The same allocation holds
// input and output; each integration invocation owns exactly one entry.
const vec3 extinction=vec3(.292,.107,.066);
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
    f=mix(smoothstep(vec2(.4),vec2(.6),f),f,scene.shadow.w);
    return mix(mix(lightTap(a,top,t,q,plane),lightTap(a+ivec2(1,0),top,t,q,plane),f.x),
               mix(lightTap(a+ivec2(0,1),top,t,q,plane),lightTap(a+1,top,t,q,plane),f.x),f.y);
}
