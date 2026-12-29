// Six disjoint light domains per receiver. A reservoir stores the emitter
// index, effective history weight M and the normalized contribution W.
layout(buffer_reference,std430,buffer_reference_align=4) buffer Reservoirs { uint data[]; };
layout(push_constant) uniform Resampling { uvec2 previous; uvec2 current; } di;
const uint DI_GROUPS=6u;

uint diIndex(ivec2 cell) {
    return 64u+(uint(cell.y)*((scene.dims.x+1u)/2u)+uint(cell.x))*(DI_GROUPS+1u);
}

uint diHash(uint x) {
    x=x*747796405u+2891336453u;
    x=((x>>((x>>28u)+4u))^x)*277803737u;
    return (x>>22u)^x;
}

float diRand(uint x) { return float(diHash(x)>>8)*(1./16777216.); }

float diTarget(vec3 point,vec3 n,int id) {
    Emitter light=scene.lights[id];
    vec3 d=light.centerPower.xyz-point;
    float d2=dot(d,d), cosine=dot(n,d);
    if(d2>=225. || cosine<=0.)return 0.;
    float w=cosine*inversesqrt(max(.001,d2))*light.centerPower.w*(1.-d2/225.)/(d2+.65);
    if(w<.0001)return 0.;
    uint faces=light.tag&63u;
    if(faces!=0u && visibleFaces(-d,faces)==0)return 0.;
    return w*max(.001,dot(light.color,vec3(.3,.4,.3)));
}

uint diPlane(vec3 point,vec3 n) {
    uint face=n.x!=0.?(n.x>0.?1u:2u):n.y!=0.?(n.y>0.?3u:4u):(n.z>0.?5u:6u);
    return (floatBitsToUint(dot(n,point))&~7u)|face;
}

uint diHistory(ivec2 cell,uint plane) {
    if(any(greaterThanEqual(uvec2(cell)*2u,scene.dims.xy)))return 0u;
    uint offset=diIndex(cell);
    uint entry=Reservoirs(di.previous).data[offset];
    if((entry&7u)!=(plane&7u) ||
       abs(uintBitsToFloat(entry&~7u)-uintBitsToFloat(plane&~7u))>.003)return 0u;
    return offset+1u;
}

vec3 resampleDirect(vec3 point,vec3 n,ivec2 base,uint pixel) {
    uint outIndex=diIndex(base/2);
    Reservoirs(di.current).data[outIndex]=diPlane(point,n);
    uint rng=diHash(pixel+scene.mode.x*1664525u);
    uvec2 old=uvec2(0);
    if(any(notEqual(di.previous,uvec2(0)))) {
        vec3 prev=point+scene.eyeDeltaValid.xyz;
        float z=dot(prev,scene.oldForward.xyz);
        if(z>.01) {
            vec2 xy=vec2(dot(prev,scene.oldRightX.xyz)/scene.oldRightX.w,
                         dot(prev,scene.oldUpY.xyz)/scene.oldUpY.w)/z;
            vec2 uv=(xy*.5+.5)*vec2(scene.dims.xy)-scene.jitter.zw;
            ivec2 cell=ivec2(floor(uv*.5));
            const ivec2 taps[4]=ivec2[](ivec2(1,0),ivec2(-1,0),ivec2(0,1),ivec2(0,-1));
            uint plane=diPlane(prev,n);
            old.x=diHistory(cell,plane);
            old.y=diHistory(cell+taps[rng&3u]*int(1u+((rng>>2u)&3u)),plane);
        }
    }
    vec3 sum=vec3(0);
    int count=int(scene.lightCount);
    for(uint group=0u;group<DI_GROUPS;group++) {
        int start=int(group)*count/int(DI_GROUPS), end=int(group+1u)*count/int(DI_GROUPS);
        float total=0.,selected=0.;
        int chosen=-1;
        // The fresh proposal enumerates this stratum once. It contributes
        // one complete estimate, in the same units as a reused reservoir.
        for(int slot=start;slot<end;slot++) {
            int id=int(Reservoirs(di.current).data[slot]);
            float w=diTarget(point,n,id);
            total+=w;
            if(w>0. && diRand(rng+uint(id)) * total < w) {
                selected=w;
                chosen=id;
            }
        }
        float m=1.;
        if(chosen>=0) for(int k=0;k<2;k++) {
            if(old[k]==0u)continue;
            uint packed=Reservoirs(di.previous).data[old[k]+group];
            if(packed==0u)continue;
            int id=int(packed&63u);
            if(id>=count)continue;
            float target=diTarget(point,n,id);
            if(target<=0.)continue;
            float history=min(float((packed>>6)&15u),1.);
            float w=target*history*unpackHalf2x16(packed).y;
            total+=w;
            m+=history;
            if(diRand(rng+64u+2u*group+uint(k))*total<w) {
                selected=target;
                chosen=id;
            }
        }
        uint saved=0u;
        if(chosen>=0) {
            float scale=total/(m*selected);
            // Never reuse visibility. The current ray still resolves colored
            // glass, moving occluders and the actual emitter face integral.
            sum+=scale*illuminate(point,n,chosen,pixel+uint(chosen)*1307u,true,SCENE_MASK,true);
            if(scale<65504.)saved=uint(chosen)|(uint(m)<<6)|(packHalf2x16(vec2(0,scale))&0xffff0000u);
        }
        Reservoirs(di.current).data[outIndex+1u+group]=saved;
    }
    return sum;
}
