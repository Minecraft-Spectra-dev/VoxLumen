// Filter along the projected shaft and reconstruct across it with two
// taps. Do not blend a foreground wall with the air behind its silhouette.
vec4 airAt(vec2 uv,float depth,bool sky) {
    ivec2 size=ivec2(scene.volumeGrid.xy);
    int count=int(scene.volumeGrid.z),stride=size.x*size.y;
    float endZ=log2(1.+min(depth,scene.air.y)*.25)/log2(1.+scene.air.y*.25);
    float z=endZ*float(count);
    int layer=min(int(z),count-1);
    vec2 grid=uv*vec2(size);
    vec3 l=scene.sun.xyz;
    vec2 t=vec2(dot(l,scene.rightX.xyz)/scene.rightX.w,dot(l,scene.upY.xyz)/scene.upY.w);
    t=(t-(2.*uv-1.)*dot(l,scene.forwardFar.xyz))*vec2(size);
    float stagger=airStagger();
    bool vertical=abs(t.y)>abs(t.x);
    if(vertical) { grid=grid.yx; t=t.yx; size=size.yx; }
    float slope=t.y*sign(t.x)/max(1.,abs(t.x));
    // Become bilinear at a change of major axis or near the vanishing point.
    float steer=(1.-smoothstep(.78,1.,abs(slope)))*smoothstep(0.,12.,abs(t.x));
    if(scene.volumeLight.x==0. || scene.sky.w==0.)steer=0.;
    ivec2 stepXY=vertical?ivec2(size.y,1):ivec2(1,size.x);
    float f=fract(grid.x);
    vec3 linear=max(vec3(0),1.-abs(vec3(-.5,.5,1.5)-f));
    vec3 w=mix(linear,.5*vec3(1.-f,1.,f),steer);
    // Dense banks of emitters have interleaved visibility. Use a separable
    // quadratic B-spline on the same endpoint guide, also on cached frames.
    bool dense=scene.lightCount>=24. && scene.volumeLight.y>0.;
    if(dense)w=vec3(.5*(1.-f)*(1.-f),.5+f*(1.-f),.5*f*f);
    vec4 result=vec4(0);
    float total=0.;
    for(int i=0;i<3;i++) {
        int x=clamp(int(grid.x)+i-1,0,size.x-1);
        float y=grid.y-.5+steer*slope*(float(i)-.5-f)-airOffset(x,stagger);
        int column=int(scene.volumeGrid.w)+x*stepXY.x;
        int row=int(floor(y+(dense?.5:0.)));
        for(int j=dense?-1:0;j<2;j++) {
            int base=column+clamp(row+j,0,size.y-1)*stepXY.y;
            // Staggered columns fill the half-row gap, allowing a narrower tent.
            float dist=abs(y-float(row+j));
            float weight=w[i]*(dense?(dist<.5?.75-dist*dist:.5*(1.5-dist)*(1.5-dist)):
                                      max(0.,1.-dist*(1.+.78*stagger)));
            uvec2 top=clouds.pixels[base+count*stride];
            float stop=float(top.y>>24u)/255.;
            // Reject an earlier ceiling before it darkens a slit just below
            // its lip. One quantization step of slack keeps flat walls smooth.
            float miss=smoothstep(.0045,.016,abs(stop-endZ));
            weight*=1.-.99*miss;
            vec4 sampleValue;
            if(sky) {
                float shade=float((top.y>>16u)&255u)/255.;
                sampleValue=vec4(unpackHalf2x16(top.x),unpackHalf2x16(top.y).x,shade*shade);
            } else {
                vec4 a=layer==0?vec4(0):cloudTexel(base+(layer-1)*stride);
                sampleValue=mix(a,cloudTexel(base+layer*stride),z-float(layer));
            }
            result+=weight*sampleValue;
            total+=weight;
        }
    }
    return result/total;
}
void throughAir(ivec2 pixel,float start,float len,float surface,inout vec3 direct,inout vec3 weight) {
    if(scene.volumeGrid.x==0u || start>=scene.air.y || len<=0.)return;
    vec2 uv=(vec2(pixel)+.5+scene.jitter.xy)/vec2(scene.dims.xy);
    vec3 light=vec3(0);
    float trans=1.;
    vec4 begin=start>0.?airAt(uv,start,false):vec4(0);
    if(surface>0.) {
        vec4 end=airAt(uv,start+len,false);
        // Remove the part already traveled, including glass or water intervals.
        // Incoming weight carries transmission and tint at the interfaces.
        light=max(vec3(0),end.rgb-begin.rgb)*exp(begin.a);
        // Switching a lamp in a skyless room must not dim the rest of the
        // world. Fade the daylight extinction with the directional source.
        float ambient=scene.sky.w*scene.sun.w*smoothstep(0.,.06,abs(scene.sun.y));
        trans=mix(1.,exp(min(0.,begin.a-end.a)),ambient*min(1.,scene.volumeLight.x));
    }
    if(surface<1.) {
        vec4 sky=airAt(uv,scene.air.y,true);
        // Do not add near-camera/held light again behind a transparent pane.
        vec3 extra=max(sky.rgb-begin.rgb,vec3(0))*exp(begin.a);
        light=mix(extra,light,surface);
        trans=mix(1.-sky.a*(1.-start/scene.air.y),trans,surface);
    }
    direct+=weight*light;
    weight*=trans;
}
