// Six disjoint light domains per receiver. A reused reservoir always counts
// as one proposal. Zero FP16 weight marks an empty sample. The two spare
// bits above the 15-bit ID and positive weight identify the receiver cell.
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
    Emitter light=lightAt(id);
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

// Two receivers that see the same lamp are less than 30 blocks apart.
// Sections four cells apart have at least 48 blocks between them, so the
// low two bits per axis disambiguate every possible shared emitter.
uvec3 diSection(vec3 point) {
    vec3 phase=uintBitsToFloat(scene.objects[scene.lightGrid.x-1u].xyz);
    uvec3 key=uvec3(ivec3(floor((point+phase)/16.)));
    return ((key&1u)<<15u)|((key&2u)<<30u);
}

uint diHistory(ivec2 cell,uint plane,uvec3 section) {
    if(any(greaterThanEqual(uvec2(cell)*2u,scene.dims.xy)))return 0u;
    uint offset=diIndex(cell);
    uint entry=Reservoirs(di.previous).data[offset];
    if((entry&7u)!=(plane&7u) ||
       abs(uintBitsToFloat(entry&~7u)-uintBitsToFloat(plane&~7u))>.003)return 0u;
    // A light can remain in the same stratum number across a seam while
    // that stratum's other emitters (and therefore its total power) change.
    if(scene.lightGrid.x!=0u) for(uint axis=0u;axis<3u;axis++) {
        uint word=Reservoirs(di.previous).data[offset+1u+axis];
        if((word&0x80008000u)!=section[axis])return 0u;
    }
    return offset+1u;
}

vec3 resampleDirect(vec3 point,vec3 n,ivec2 base,uint pixel,uvec2 range) {
    bool indexed=scene.lightGrid.x!=0u;
    uvec3 section=indexed?diSection(point):uvec3(0);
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
            old.x=diHistory(cell,plane,section);
            old.y=diHistory(cell+taps[rng&3u]*int(1u+((rng>>2u)&3u)),plane,section);
        }
    }
    vec3 sum=vec3(0);
    int count=int(range.y);
    for(uint group=0u;group<DI_GROUPS;group++) {
        int start=int(group)*count/int(DI_GROUPS), end=int(group+1u)*count/int(DI_GROUPS);
        float total=0.,selected=0.;
        int chosen=-1;
        uvec2 previous=uvec2(0);
        for(int k=0;k<2;k++) {
            if(old[k]!=0u)previous[k]=Reservoirs(di.previous).data[old[k]+group];
        }
        vec2 target=vec2(0);
        // The fresh proposal enumerates this stratum once. It contributes
        // one complete estimate, in the same units as a reused reservoir.
        for(int slot=start;slot<end;slot++) {
            int id=indexed?lightId(range,slot):int(Reservoirs(di.current).data[slot]);
            float w=diTarget(point,n,id);
            // Revalidate both proposals against the current candidate list.
            if((previous.x&32767u)==uint(id))target.x=w;
            if((previous.y&32767u)==uint(id))target.y=w;
            total+=w;
            if(w>0. && diRand(rng+uint(id)) * total < w) {
                selected=w;
                chosen=id;
            }
        }
        float m=1.;
        if(chosen>=0) for(int k=0;k<2;k++) {
            uint packed=previous[k]&0x7fff7fffu;
            if((packed>>16)==0u || target[k]<=0.)continue;
            float w=target[k]*unpackHalf2x16(packed).y;
            total+=w;
            m+=1.;
            if(diRand(rng+(indexed?32768u:64u)+2u*group+uint(k))*total<w) {
                selected=target[k];
                chosen=int(packed&32767u);
            }
        }
        uint saved=group<3u?section[group]:0u;
        if(chosen>=0) {
            float scale=total/(m*selected);
            // Never reuse visibility. The current ray still resolves colored
            // glass, moving occluders and the actual emitter face integral.
            sum+=scale*illuminate(point,n,chosen,pixel+uint(chosen)*1307u,true,SCENE_MASK);
            // Fresh proposals include the winner, hence scale >= 1/m.
            if(scale<65504.)saved|=uint(chosen)|(packHalf2x16(vec2(0,scale))&0x7fff0000u);
        }
        Reservoirs(di.current).data[outIndex+1u+group]=saved;
    }
    return sum;
}
