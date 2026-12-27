// Cumulative single scattering at a radial distance. Slice zero at the eye
// is implicit. Bilinearly interpolate overlapping 2x2 averages. Equal phase
// weights cancel the interleaved pattern even between the grid centers.
vec4 airLayer(vec2 uv,uint layer) {
    if(layer==0u)return vec4(0);
    ivec2 size=ivec2(scene.volumeGrid.xy);
    vec2 grid=uv*vec2(size);
    ivec2 center=ivec2(floor(grid));
    vec2 f=fract(grid);
    vec3 wx=.5*vec3(1.-f.x,1.,f.x),wy=.5*vec3(1.-f.y,1.,f.y);
    int base=int(scene.volumeGrid.w)+int(layer-1u)*size.x*size.y;
    ivec3 x=clamp(center.x+ivec3(-1,0,1),0,size.x-1);
    vec4 result=vec4(0);
    for(int i=0;i<3;i++) {
        int row=base+clamp(center.y+i-1,0,size.y-1)*size.x;
        result+=wy[i]*(wx.x*cloudTexel(row+x.x)+wx.y*cloudTexel(row+x.y)+wx.z*cloudTexel(row+x.z));
    }
    return result;
}
vec4 airAt(vec2 uv,float depth) {
    uint count=scene.volumeGrid.z;
    if(depth>=scene.air.y)return airLayer(uv,count);
    float z=log2(1.+depth*.25)*float(count)/log2(1.+scene.air.y*.25);
    uint layer=min(uint(z),count-1u);
    return mix(airLayer(uv,layer),airLayer(uv,layer+1u),z-float(layer));
}
void throughAir(ivec2 pixel,float start,float len,float surface,inout vec3 direct,inout vec3 weight) {
    if(scene.volumeGrid.x==0u || start>=scene.air.y || len<=0.)return;
    vec2 uv=(vec2(pixel)+.5+scene.jitter.xy)/vec2(scene.dims.xy);
    vec3 light=vec3(0);
    float trans=1.;
    vec4 begin=start>0.?airAt(uv,start):vec4(0);
    if(surface>0.) {
        vec4 end=airAt(uv,start+len);
        // Remove the part already traveled, including glass or water intervals.
        // Incoming weight carries transmission and tint at the interfaces.
        light=max(vec3(0),end.rgb-begin.rgb)*exp(begin.a);
        // Switching a lamp in a skyless room must not dim the rest of the
        // world. Fade the daylight extinction with the directional source.
        float ambient=scene.sky.w*scene.sun.w*smoothstep(0.,.06,abs(scene.sun.y));
        trans=mix(1.,exp(min(0.,begin.a-end.a)),ambient*min(1.,scene.volumeLight.x));
    }
    if(surface<1.) {
        vec4 sky=airLayer(uv,scene.volumeGrid.z+1u);
        // Do not add near-camera/held light again behind a transparent pane.
        vec3 extra=max(sky.rgb-begin.rgb,vec3(0))*exp(begin.a);
        light=mix(extra,light,surface);
        trans=mix(1.-sky.a*(1.-start/scene.air.y),trans,surface);
    }
    direct+=weight*light;
    weight*=trans;
}
