// Four adjacent columns bracket exactly the same fractional fog depth.
// Filter premultiplied radiance and transmittance with the same weights.
// Interpolating optical depth instead would darken the edge against the sky.
const vec4 CLEAR_FOG=vec4(0.,0.,0.,1.);
vec4 fogAt(vec2 uv,vec2 span,float t) {
    if(t<=span.x)return CLEAR_FOG;
    ivec2 size=ivec2(scene.fogGrid.xy);
    vec2 xy=clamp(uv*vec2(size)-.5,vec2(0),vec2(size-1));
    ivec2 a=ivec2(xy),b=min(a+1,size-1);
    vec2 f=fract(xy);
    int count=int(scene.fogGrid.z),stride=size.x*size.y;
    float z=float(count);
    if(t<span.y) {
        float width=span.y-span.x,offset=t-span.x;
        vec2 front=fogNearRange(width,z);
        z=offset<=front.x ? front.y*(offset/front.x)
          : front.y+(z-front.y)*log2(1.+(offset-front.x)/24.)/max(1e-6,log2(1.+(width-front.x)/24.));
    }
    int layer=min(int(z),count-1);
    int base=int(scene.fogGrid.w)+layer*stride;
    vec4 sum=vec4(0);
    for(int i=0;i<4;i++) {
        int index=base+((i&1)==0?a.x:b.x)+((i&2)==0?a.y:b.y)*size.x;
        float w=((i&1)==0?1.-f.x:f.x)*((i&2)==0?1.-f.y:f.y);
        vec4 sampleFog=cloudTexel(index);
        if(t<span.y) {
            vec4 prev=layer>0?cloudTexel(index-stride):CLEAR_FOG;
            sampleFog=mix(prev,sampleFog,clamp(z-float(layer),0.,1.));
        }
        sum+=w*sampleFog;
    }
    return sum;
}

void cameraFog(ivec2 pixel,vec3 d,float t0,float t1,float sky,inout vec3 direct,inout vec3 weight) {
    if(scene.fogGrid.x==0u || t1<=2.)return;
    float outside=fogExposure(sky);
    if(outside<=0.)return;
    vec2 span=fogSpan(scene.cloudOrigin.z,d.y,FOG_LIMIT);
    if(t1<=span.x || t0>=span.y || span.x>=span.y)return;
    vec2 uv=(vec2(pixel)+.5+scene.jitter.xy)/vec2(scene.dims.xy);
    vec4 end=fogAt(uv,span,t1);
    vec4 start=t0>span.x?fogAt(uv,span,t0):CLEAR_FOG;
    float ratio=outside/max(.002,start.a);
    direct+=weight*ratio*max(vec3(0),end.rgb-start.rgb);
    weight*=1.-ratio*max(0.,start.a-end.a);
}
