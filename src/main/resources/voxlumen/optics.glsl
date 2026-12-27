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
float sunStrength(){
    return scene.sun.w*scene.sun.w;
}
vec3 waterAmbient() {
    float day=smoothstep(-.1,.35,scene.sun.y)*scene.sky.w;
    return vec3(.006,.066,.102)*(.084+.916*day*mix(.48,1.,scene.sun.w));
}
float lightTap(ivec2 p,float top,float t,vec2 q,vec3 plane) {
    if(!inside(p,LIGHT))return 0.;
    int j=layerAt(p/LIGHT_SUB,top);
    if(j<0)return 0.;
    int id=sunIndex(p,j);
    // The cached rays are parallel but start at different water-surface points.
    // Intersect each ray with the receiver plane BEFORE filtering visibility.
    // Comparing all four depths to t makes a vertical wall shadow itself in bands.
    vec2 offset=(vec2(p)-q)/float(LIGHT_SUB);
    float receiver=t+dot(offset,plane.xz)+(sea.columns[columnIndex(p/LIGHT_SUB)][j]-top)*plane.y;
    vec2 beam=unpackHalf2x16(sea.beam[id]);
    float vis=beam.y*smoothstep(-.018,.006,beam.x-max(0.,receiver));
    if(causticStrength()==0. || frozen(p/LIGHT_SUB,j))return vis;
    float caustic=clamp(float(sea.flux[id])/1024.,.18,4.25);
    return vis*mix(1.,caustic,causticStrength()*smoothstep(.18,2.9,t)*(1.-smoothstep(10.,25.,t)));
}
float sunAccess(vec2 local,float top,float t,vec3 plane) {
    vec2 q=local*LIGHT_SUB-.5;
    ivec2 a=ivec2(floor(q));vec2 f=fract(q);
    f=mix(smoothstep(vec2(.4),vec2(.6),f),f,scene.shadow.w);
    return mix(mix(lightTap(a,top,t,q,plane),lightTap(a+ivec2(1,0),top,t,q,plane),f.x),
               mix(lightTap(a+ivec2(0,1),top,t,q,plane),lightTap(a+1,top,t,q,plane),f.x),f.y);
}
