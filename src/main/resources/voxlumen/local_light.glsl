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
vec3 faceLight(vec3 p,vec3 n,vec3 delta,int face,uint pixel,bool temporal,uint rayMask,bool resampled) {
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
    bool filtering=temporal && ((scene.mode.z&255u)!=0u || progressiveRendering());
    uint blur=shadowBudget();
    if(blur==0u) {
        float dist=sqrt(d2);
        return power*beamFilter(p,center/dist,dist-BIAS,rayMask);
    }
    int taps=filtering ? (d2<16 ? (blur==3u?6:4) : (d2<49 ? 2:1))
            : ((scene.mode.z&255u)==0u ? 9 : (d2<16 ? (blur==3u?9:4) : (d2<49 ? 4:1)));
    // Spend rays on distinct emitters. Preserve the full near-field integral.
    if(resampled && filtering && d2>=4.)taps=d2<9.?2:1;
    float spread=scene.shadow.y;
    vec2 phase=vec2(0);
    if(filtering) {
        uint h=(pixel+uint(face)*101u)*747796405u+2891336453u;
        h=((h>>((h>>28u)+4u))^h)*277803737u;
        h=(h>>22u)^h;
        vec2 turn=progressiveRendering()?pathPhase(scene.mode.x):vec2(.754877666,.569840296)*float(scene.mode.x&1023u);
        phase=fract(vec2(h&65535u,h>>16)/65536.0+turn);
    }
    float total=0;
    vec3 visible=vec3(0);
    for(int k=0;k<taps;k++) {
        vec2 xy;
        if (!filtering) xy=taps==9 ? (vec2(k%3,k/3)+.5)/3 : taps==4 ? (vec2(k&1,k>>1)+.5)*.5 : vec2(.5);
        else if (taps==6) xy=(vec2(k%3,k/3)+fract(phase+float(k)*vec2(.31,.61)))/vec2(3,2);
        else if (taps==4) xy=(vec2(k&1,k>>1)+fract(phase+float(k)*vec2(.31,.61)))*.5;
        else xy=fract(phase+float(k)*vec2(.5,.5));
        // Stay just inside the face footprint and just outside its plane.
        vec3 toFace=center+u*((xy.x*2-1)*spread)+v*((xy.y*2-1)*spread)+facing*BIAS;
        float len2=max(1e-9,dot(toFace,toFace));
        float len=sqrt(len2);
        float w=max(dot(n,toFace),0)/(len2*len2);
        total+=w;
        if(w>0)visible+=w*beamFilter(p,toFace/len,len-BIAS,rayMask);
    }
    return power*visible/max(total,1e-9);
}

vec3 illuminate(vec3 p,vec3 n,int id,uint pixel,bool temporal,uint rayMask,bool resampled) {
    if(id<0) return vec3(0);
    Emitter light=lightAt(id);
    vec4 emitter=light.centerPower;
    vec3 color=light.color;
    vec3 delta=emitter.xyz-p;
    float d2=dot(delta,delta);
    float energy=emitter.w*max(0,1-d2/225);
    uint tag=light.tag;
    uint mask=tag&63u;
    if(mask==0u) {
        float r=sqrt(max(d2,1e-8));
        vec3 dir=delta/r;
        uint blur=shadowBudget();
        float radius=min(.2*r,scene.shadow.z);
        int taps=blur==0u || d2>49 ? 1 : int[](1,3,4,7)[blur];
        uint owner=tag>>6;
        uint flags=shadowFlags(owner);
        // Held lights in first person sit inside the player's collision sphere (<= 0.25 blocks
        // from the eye). Exclude the self-player BLAS so the player's head does not trap them.
        uint lightMask=(owner==NO_OWNER && dot(emitter.xyz,emitter.xyz)<.1) ? WORLD_MASK : rayMask;
        if(temporal && taps>1) {
            uint h=pixel*747796405u+2891336453u;
            // An unchanged tile may be visited exactly once per 16 frames.
            // Rotate its phase too, or it will see only two of the 32 taps.
            uint cycle=scene.mode.x+((scene.mode.z&CACHE_REUSE)!=0u?scene.mode.x>>4u:0u);
            int sampleId=int(((h>>16u)+cycle*11u)&31u);
            if(progressiveRendering())sampleId=int(((h>>16u)+scene.mode.x*1265u)&2047u);
            vec3 ray=delta+diskOffset(dir,sampleId,progressiveRendering()?2048:32,radius);
            float len=length(ray);
            vec3 visible=beamFilter(p,ray/len,len-BIAS,owner,lightMask,true,flags);
            return color*energy*max(dot(n,dir),0)*visible/(d2+.65);
        }
        if(!temporal && (scene.mode.z&255u)!=0u && scene.lightCount>8 && d2>16) taps=min(taps,3);
        vec3 visible=vec3(0);
        for(int k=0;k<taps;k++) {
            vec3 ray=taps==1 ? delta : delta+diskOffset(dir,k,taps,radius);
            float dist=max(.0001,length(ray));
            visible+=beamFilter(p,ray/dist,dist-BIAS,owner,lightMask,true,flags);
        }
        return color.rgb*energy*max(dot(n,dir),0)*visible/(float(taps)*(d2+.65));
    }
    int faces=visibleFaces(-delta,mask);
    vec3 sum=vec3(0);
    while(faces!=0) {
        int face=findLSB(faces);
        faces&=faces-1;
        sum+=faceLight(p,n,delta,face,pixel,temporal,rayMask,resampled);
    }
    return color.rgb*(energy*.76*sum);
}

// One weighted reservoir per stratum. A selected emitter represents the
// total incident power in its stratum, without assuming identical colors.
// Keep the receiver normal, actual emitter visibility and soft shadow test.
vec3 gatherLights(vec3 p,vec3 n,uint pixel,uint rayMask,bool filtered,uvec2 range) {
    vec3 sum=vec3(0);
    int count=int(range.y);
    uint h=(pixel*747796405u+2891336453u);
    h=((h>>((h>>28u)+4u))^h)*277803737u;
    int stepSize=(count+7)/8;
    float phase=fract(float((h^(h>>22u))&65535u)/65536.0+float(scene.mode.x&1023u)*.754877666);
    if(!filtered){phase=.5;stepSize=(count+15)/16;}
    for(int first=0;first<count;first+=stepSize) {
        float total=0.,chosenWeight=0.;
        int chosen=-1;
        for(int i=first;i<min(first+stepSize,count);i++) {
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
        if(chosen>=0)sum+=illuminate(p,n,chosen,pixel+uint(chosen)*1307u,filtered,rayMask,false)*(total/chosenWeight);
    }
    return sum;
}
vec3 localLight(vec3 p,vec3 n,uint pixel,bool filtered,uint rayMask) {
    if(scene.lightCount==0.) return vec3(0);
    uvec2 range=lightRange(p);
    int count=int(range.y);
    if(count==0) return vec3(0);
    if((scene.mode.z&CACHE_TILES)!=0u && count>=12 && (filtered || count>=32))
        return gatherLights(p,n,pixel,rayMask,filtered,range);
    vec3 sum=vec3(0);
    for(int i=0;i<count;i++) {
        int id=lightId(range,i);
        vec4 source=lightAt(id).centerPower;
        vec3 diff=source.xyz-p;
        float d2=dot(diff,diff);
        float cosine=dot(n,diff);
        if(d2>=225 || cosine<=0) continue;
        float w=cosine*inversesqrt(max(.001,d2))*source.w*(1-d2/225)/(d2+.65);
        if(w<.0001) continue;
        sum+=illuminate(p,n,id,pixel+uint(id)*1307u,filtered && ((scene.mode.z&255u)!=0u || progressiveRendering()),rayMask,false);
    }
    return sum;
}
vec3 localLight(vec3 p,vec3 n,uint pixel,bool filtered) {
    return localLight(p,n,pixel,filtered,SCENE_MASK);
}
