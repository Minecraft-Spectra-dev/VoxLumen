#ifndef LIGHT_LIST_ONLY
vec2 lightPhase(uint pixel) {
    uint h=sampleHash(pixel);
    vec2 turn=progressiveRendering()?pathPhase(scene.mode.x):vec2(.754877666,.569840296)*float(scene.mode.x&1023u);
    return fract(vec2(h&65535u,h>>16u)/65536.+turn);
}

// Integrate the projected solid angle of a nearby unoccluded square. A center-point
// inverse-square estimate produces a dark seam where a cube touches a receiving floor.
vec3 edgeIntegral(vec3 a,vec3 b) {
    vec3 v=cross(a,b);
    float m=length(v);
    return v*(atan(m,dot(a,b))/max(m,1e-8));
}
float projectedSquare(vec3 center,vec3 u,vec3 v,vec3 n) {
    vec3 a=center-u-v,b=center+u-v,c=center+u+v,d=center-u+v;
    vec3 integral=edgeIntegral(a,b)+edgeIntegral(b,c)+edgeIntegral(c,d)+edgeIntegral(d,a);
    return .5*abs(dot(n,integral));
}
vec3 faceLight(vec3 p,vec3 n,vec3 delta,int face,uint pixel,bool temporal,uint rayMask) {
    int axis=face>>1;
    vec3 facing=vec3(0),u=vec3(0),v=vec3(0);
    facing[axis]=(face&1)==0 ? -1:1;
    u[(axis+1)%3]=.5;
    v[(axis+2)%3]=.5;
    vec3 center=delta+.5*facing;
    float normalDistance=dot(n,center);
    if (normalDistance<=0) return vec3(0);
    float d2=dot(center,center);
    float power=normalDistance*max(-dot(center,facing),0)/(d2*d2);
    if(d2<9) power=mix(projectedSquare(center,u,v,n),power,smoothstep(4,9,d2));
    if(power<.00002) return vec3(0);
    // Stratify the face rather than choosing a new point emitter each frame. Only the
    // fractional visibility is sampled. Unblocked faces have no sampling noise.
    bool filtering=temporal && (filterQuality()!=0u || progressiveRendering());
    uint blur=shadowBudget();
    int taps=filtering ? (d2<16 ? (blur==3u?6:4) : (d2<49 ? 2:1))
            : (filterQuality()==0u ? 9 : (d2<16 ? (blur==3u?9:4) : (d2<49 ? 4:1)));
    float spread=scene.shadow.y;
    vec2 phase=filtering && blur!=0u ? lightPhase(pixel+uint(face)*101u) : vec2(0);
    float total=0;
    vec3 visible=vec3(0);
    // A sharp shadow uses the centre without the soft filter's plane bias.
    if(blur==0u)taps=1;
    for(int k=0;k<taps;k++) {
        vec3 toFace=center;
        float len2=d2,w=1.;
        if(blur!=0u) {
            vec2 xy;
            if (!filtering) xy=taps==9 ? (vec2(k%3,k/3)+.5)/3 : taps==4 ? (vec2(k&1,k>>1)+.5)*.5 : vec2(.5);
            else if (taps==6) xy=(vec2(k%3,k/3)+fract(phase+float(k)*vec2(.31,.61)))/vec2(3,2);
            else if (taps==4) xy=(vec2(k&1,k>>1)+fract(phase+float(k)*vec2(.31,.61)))*.5;
            else xy=fract(phase+float(k)*vec2(.5,.5));
            // Stay just inside the face footprint and just outside its plane.
            toFace=center+u*((xy.x*2-1)*spread)+v*((xy.y*2-1)*spread)+facing*BIAS;
            len2=max(1e-9,dot(toFace,toFace));
            w=max(dot(n,toFace),0)/(len2*len2);
        }
        total+=w;
        float len=sqrt(len2);
        if(w>0)visible+=w*beamFilter(p,toFace/len,len-BIAS,rayMask);
    }
    return power*visible/max(total,1e-9);
}

vec3 illuminate(vec3 p,vec3 n,int id,uint pixel,bool temporal,uint rayMask,bool knownClear) {
    if(id<0) return vec3(0);
    Emitter light=lightAt(id);
    vec4 emitter=light.centerPower;
    vec3 color=light.color;
    vec3 delta=emitter.xyz-p;
    float d2=dot(delta,delta);
    float energy=emitter.w*max(0,1-d2/225);
    uint tag=light.tag;
    uint mask=tag&63u;
#if defined(REFLECTION_GATHER) || defined(DIFFUSE_BEAMS)
    // The cell proof leaves every non-point source unresolved. Make that
    // invariant explicit so the clear path does not inline area-light rays.
    if(knownClear)mask=0u;
#endif
    if(mask==0u) {
        float r=sqrt(max(d2,1e-8));
        vec3 dir=delta/r;
        uint blur=shadowBudget();
        float radius=min(.2*r,scene.shadow.z);
        float reach=localDiskRange();
        int taps=blur==0u || d2>reach*reach ? 1 : d2>49. ? 3 : int[](1,3,4,7)[blur];
        uint owner=tag>>6;
        uint flags=shadowFlags(owner);
        // Held lights in first person sit inside the player's collision sphere (<= 0.25 blocks
        // from the eye). Exclude the self-player BLAS so the player's head does not trap them.
        uint lightMask=(owner==NO_OWNER && dot(emitter.xyz,emitter.xyz)<.1) ? WORLD_MASK : rayMask;
        // A temporal sample uses one point of the full disk sequence.
        bool single=temporal && taps>1;
        int first=0;
        if(single) {
            uint h=sampleHash(pixel);
            // An unchanged tile may be visited exactly once per 16 frames.
            // Rotate its phase too, or it will see only two of the 32 taps.
            uint cycle=scene.mode.x+((scene.mode.z&CACHE_REUSE)!=0u?scene.mode.x>>4u:0u);
            first=int(((h>>16u)+cycle*11u)&31u);
            if(progressiveRendering())first=int(((h>>16u)+scene.mode.x*1265u)&2047u);
            taps=progressiveRendering()?2048:32;
        } else if(!temporal && filterQuality()!=0u && scene.lightCount>8 && d2>16) {
            taps=min(taps,3);
        }
        int samples=single?1:taps;
        vec3 visible=vec3(0);
        if(knownClear)visible=vec3(samples);
        else for(int k=0;k<samples;k++) {
            vec3 ray=taps==1 ? delta : delta+diskOffset(dir,first+k,taps,radius);
            float dist=length(ray);
            if(!single)dist=max(.0001,dist);
            visible+=beamFilter(p,ray/dist,dist-BIAS,owner,lightMask,true,flags);
        }
        return color.rgb*energy*max(dot(n,dir),0)*visible/(float(samples)*(d2+.65));
    }
    int faces=visibleFaces(-delta,mask);
    vec3 sum=vec3(0);
    while(faces!=0) {
        int face=findLSB(faces);
        faces&=faces-1;
        sum+=faceLight(p,n,delta,face,pixel,temporal,rayMask);
    }
    return color.rgb*(energy*.76*sum);
}

vec3 illuminate(vec3 p,vec3 n,int id,uint pixel,bool temporal,uint rayMask) {
    return illuminate(p,n,id,pixel,temporal,rayMask,false);
}

// Select one emitter per stratum. The weighted path represents the entire
// stratum, while the exact path evaluates every qualifying source directly.
int chooseLight(vec3 p,vec3 n,uvec2 range,int begin,int end,inout float phase,out float scale) {
    int chosen=-1;
    float total=0.,chosenWeight=0.;
    for(int i=begin;i<end;i++) {
        int id=lightId(range,i);
        Emitter light=lightAt(id);
        vec3 diff=light.centerPower.xyz-p;
        float d2=dot(diff,diff);
        float cosine=dot(n,diff);
        if(d2>=225. || cosine<=0.)continue;
        float w=cosine*inversesqrt(max(.001,d2))*light.centerPower.w*(1.-d2/225.)/(d2+.65);
        if(w<.0001)continue;
        uint mask=light.tag&63u;
        if(mask!=0u && visibleFaces(-diff,mask)==0)continue;
        total+=w;
        // Recycle the residual uniform deviate after the binary choice.
        float draw=phase*total;
        if(draw<w || chosen<0) {
            chosen=id;
            chosenWeight=w;
            phase=draw/w;
        }else phase=(draw-w)/max(total-w,1e-10);
        phase=fract(phase+.618033989);
    }
    scale=chosen<0 ? 0. : total/chosenWeight;
    return chosen;
}
#endif

#ifdef LIGHT_LIST_ONLY
// Private to one beam_list invocation. The same receiver accounts for
// all four words of its light list, including lights already known clear.
vec3 receiverGain=vec3(0);
float remainingRadiance=0.;
#endif
bool contributes(vec3 p,vec3 n,int id) {
#ifdef LIGHT_LIST_ONLY
    Emitter lamp=lightAt(id);
    vec4 source=lamp.centerPower;
#else
    vec4 source=lightAt(id).centerPower;
#endif
    vec3 diff=source.xyz-p;
    float d2=dot(diff,diff);
    float cosine=dot(n,diff);
    if(d2>=225 || cosine<=0)return false;
    float w=cosine*inversesqrt(max(.001,d2))*source.w*(1-d2/225)/(d2+.65);
#ifdef LIGHT_LIST_ONLY
    // Disk samples only affect visibility. Unit visibility bounds the
    // contribution in every channel outside the near-field clamp.
    if(remainingRadiance>0. && w>=.0001 && (lamp.tag&63u)==0u && d2>=.001) {
        vec3 rgb=abs(receiverGain*lamp.color);
        float upper=w*max(rgb.r,max(rgb.g,rgb.b));
        if(upper<remainingRadiance) {
            remainingRadiance-=upper;
            return false;
        }
    }
#endif
    return w>=.0001;
}

#if defined(LIGHT_LIST_ONLY) || (defined(SHADOW_CELLS) && !defined(LOD_DIFFUSE))
// Keep the ordered indices for point lights and emitting block faces.
uvec4 qualifiedLights(vec3 p,vec3 n,uvec2 range,uvec4 alive) {
    int count=int(range.y);
    uvec4 qualified=uvec4(0u);
    for(int base=0;base<count;base+=32) {
        uint pending=alive[base>>5] & (~0u>>(32-min(count-base,32)));
        uint live=0u;
        while(pending!=0u) {
            int k=findLSB(pending);
            pending&=pending-1u;
            if(contributes(p,n,lightId(range,base+k)))live|=1u<<k;
        }
        qualified[base>>5]=live;
    }
    return qualified;
}
#endif

#ifndef LIGHT_LIST_ONLY
vec3 localLight(vec3 p,vec3 n,uint pixel,bool filtered,uint rayMask) {
    if(scene.lightCount==0.) return vec3(0);
    uvec2 range=lightRange(p);
    int count=int(range.y);
    if(count==0) return vec3(0);
    vec3 sum=vec3(0);
#ifdef SHADOW_CELLS
    // RR only. Keep the original list order and disk sequence. Neither the
    // weight nor the shading normal is shared between receivers.
    bool temporal=filtered && (scene.mode.z&255u)!=0u;
    uvec4 clearMask;
    uvec4 alive=coveredLights(p,n,range,clearMask);
#ifdef LOD_DIFFUSE
    // The diffuse pass also holds the state of the next bounce. Keep
    // just one word of pending lights live there.
    for(int base=0;base<count;base+=32) {
        uint live=alive[base>>5] & (~0u>>(32-min(count-base,32)));
        while(live!=0u) {
            int k=findLSB(live);
            live&=live-1u;
            int id=lightId(range,base+k);
            if(!contributes(p,n,id))continue;
            bool knownClear=(clearMask[base>>5]&(1u<<k))!=0u;
            sum+=illuminate(p,n,id,pixel+uint(id)*1307u,temporal,rayMask,knownClear);
        }
    }
#else
    // Nearby reflections rarely qualify for the same number of lights
    // in each word. Filter all 128 slots first so the lanes can continue
    // tracing across word boundaries, in the original summation order.
    uvec4 qualified=qualifiedLights(p,n,range,alive);
    while(any(notEqual(qualified,uvec4(0u)))) {
        int part=qualified.x!=0u?0:qualified.y!=0u?1:qualified.z!=0u?2:3;
        uint live=qualified[part];
        int k=findLSB(live);
        qualified[part]=live&(live-1u);
        int id=lightId(range,32*part+k);
        bool knownClear=(clearMask[part]&(1u<<k))!=0u;
        sum+=illuminate(p,n,id,pixel+uint(id)*1307u,temporal,rayMask,knownClear);
    }
#endif
#else
#ifdef INTEGRATED_RR
    bool gather=false;
#else
    bool gather=(scene.mode.z&CACHE_TILES)!=0u && count>=12 && (filtered || count>=32);
#endif
    int stepSize=gather ? (filtered ? (count+7)/8 : (count+15)/16) : 1;
    float phase=.5;
    if(gather && filtered) {
        uint h=sampleHash(pixel);
        phase=fract(float(h&65535u)/65536.0+float(scene.mode.x&1023u)*.754877666);
    }
    bool temporal=filtered && (gather || filterQuality()!=0u || progressiveRendering());
#if defined(INTEGRATED_RR) && defined(LOD_DIFFUSE)
    // Test consecutive emitters first. Walking the surviving bits low
    // to high preserves both the exact list order and sample identities.
    for(int base=0;base<count;base+=32) {
        uint live=0u;
        int end=min(count-base,32);
        for(int i=0;i<end;i++) {
            int id=lightId(range,base+i);
            if(!contributes(p,n,id))continue;
            live|=1u<<i;
        }
        while(live!=0u) {
            int id=lightId(range,base+findLSB(live));
            live&=live-1u;
            sum+=illuminate(p,n,id,pixel+uint(id)*1307u,temporal,rayMask);
        }
    }
#else
    for(int first=0;first<count;first+=stepSize) {
        int id;
        float scale=1.;
        if(gather) {
            id=chooseLight(p,n,range,first,min(first+stepSize,count),phase,scale);
            if(id<0)continue;
        } else {
            id=lightId(range,first);
            if(!contributes(p,n,id))continue;
        }
        sum+=illuminate(p,n,id,pixel+uint(id)*1307u,temporal,rayMask)*scale;
    }
#endif
#endif
    return sum;
}
vec3 localLight(vec3 p,vec3 n,uint pixel,bool filtered) {
    return localLight(p,n,pixel,filtered,SCENE_MASK);
}
#endif
