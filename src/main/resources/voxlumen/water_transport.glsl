// Inline optics for primary water interfaces. The first event evaluates both
// dielectric branches. Subsequent segments reuse the scene's normal path budget.
vec3 surfaceSun(vec3 p,vec3 n,bool wet,float top) {
    float depth=top==DRY?5.:max(0.,top-scene.tide.z-p.y);
    if(!wet || (scene.water.x&WATER_SUN)==0u || top==DRY) {
        vec3 incident=directSun(p,n,false);
        return wet?incident*extinctionOver(depth):incident;
    }
    vec3 beam=sunlightDirection();
    float nl=dot(n,beam);
    if(nl<=0.)return vec3(0);
    float t=depth/beam.y;
    vec3 entry=p+beam*t;
    vec2 local=entry.xz+scene.tide.xy;
    float w=apron(local);
    float intensity=w>0.?sunAccess(local,top,t,n/nl):0.;
    if(w<1.) {
        bool blocked=occluded(p,beam,t) || occluded(entry+beam*.004,scene.sun.xyz,min(scene.forwardFar.w,130.));
        intensity=mix(blocked?0.:1.,intensity,w);
    }
    float trans=cloudTransmission(entry,scene.sun.xyz);
    return sunEnergy()*extinctionOver(t)*(nl*intensity*sunStrength()*trans);
}

// Integrate all wet segments. Keep the first visible one for the spatially
// varying shaft pass, and never extend absorption into air or transparent glass.
void throughWater(vec3 origin,vec3 direction,float len,float top,bool representativeRay,
                  inout vec3 direct,inout vec3 weight,inout vec2 guide,inout uvec4 path) {
    vec3 trans=extinctionOver(len);
    vec3 fog=waterAmbient();
    if(top==DRY)fog*=.085;
    else if((scene.water.x&LOCAL_WATER)!=0u) {
        vec2 local=origin.xz+scene.tide.xy;
        fog*=mix(1.,.14+.86*surfaceSky(local,top),apron(local));
        fog*=.09+.91*exp(-.072*max(0.,top-scene.tide.z-origin.y-3.));
    }
    direct+=weight*fog*(1.-trans);
    if((scene.water.x&WATER_SUN)!=0u && top!=DRY && guide.x==0. && len>.012) {
        guide=vec2(min(24.,len),luma(weight));
        if(representativeRay)path=encodeWaterPath(origin,direction,guide.x,top-scene.tide.z);
    }
    weight*=trans;
}

float fresnel(vec3 d,vec3 r,vec3 n,float eta){
    float c=clamp(-dot(d,n),0.,1.),t=abs(dot(r,n));
    vec2 a=vec2(eta*c,c),b=vec2(t,eta*t);
    vec2 f=(a-b)/max(a+b,vec2(.00001));
    return clamp(.5*dot(f,f),0.,1.);
}
float foamTap(ivec2 p,float y) {
    if(!inside(p,GRID))return 0.;
    int j=openLayer(p/SUB,y);
    if(j<0)return 0.;
    return unpackHalf2x16(sea.pair[int(scene.water.z)*2*CELLS+gridIndex(p,j)].y).y;
}
// Patchy aeration only on active surface crests. Reuse the filtered 3D noise
// and cached incident light. The grid scrolls in multiples of four blocks,
// so the noise phase wraps exactly as the camera moves.
void aeration(vec3 p,vec3 n,inout vec3 direct,inout vec3 weight) {
    vec2 local=p.xz+scene.tide.xy;
    float y=scene.tide.z+p.y;
    float fade=apron(local);
    if(fade<=0.)return;
    ivec2 c=ivec2(floor(local));
    int layer=openLayer(c,y);
    if(layer<0)return;
    vec2 q=local*SUB-.5,f=fract(q);
    ivec2 a=ivec2(floor(q));
    float foam=mix(mix(foamTap(a,y),foamTap(a+ivec2(1,0),y),f.x),
                   mix(foamTap(a+ivec2(0,1),y),foamTap(a+1,y),f.x),f.y);
    // Higher gain raises wave amplitudes linearly. Aeration saturates much
    // sooner, particularly close to a first-person swimmer's eyes.
    float energy=foam*fade*(2.*scene.interactionStrength/(1.+scene.interactionStrength));
    if(energy<.08)return;
    vec2 uv=local*16.+n.xz*.38;
    float closeUp=1.-smoothstep(1.,11.,dot(p,p));
    float bubbles=noiseAt(vec3(uv,y))*.56+noiseAt(vec3(uv*3.,y+.37))*.44;
    if(closeUp>.01){
        float detail=noiseAt(vec3(uv*7.,y+1.5))*.53+noiseAt(vec3(uv*15.,y+3.1))*.47;
        bubbles=mix(bubbles,detail,closeUp*.72);
    }
    float amount=mix(.61,.14,closeUp)*smoothstep(.08,.93,energy)*smoothstep(.385,.72,bubbles);
    if(amount<.002)return;
    float sky=skyAt(c,y);
    vec3 light=sky*(vec3(.006,.011,.021)+vec3(.19,.26,.32)*daylight()*scene.sky.w);
    if((scene.water.x&WATER_SUN)!=0u){
        int i=sunIndex(ivec2(local*LIGHT_SUB),layer);
        float sun=unpackHalf2x16(sea.beam[i]).y;
        light+=sunEnergy()*(sun*sunStrength()*max(0.,dot(n,scene.sun.xyz))*.68*cloudTransmission(p,scene.sun.xyz));
    }
    direct+=weight*amount*light;
    weight*=1.-amount;
}
// Correct the hardware hit against a local tangent to the displaced wave. Intersect
// a second tangent for long grazing rays. Launch secondary rays from the corresponding
// point on the static carrier, with its geometric normal controlling the side.
vec3 waveHit(inout vec3 p,vec3 d,vec3 geometric,inout float t,out float velocity){
    velocity=0.;
    if(abs(geometric.y)<.72 || (scene.water.x&WATER_ENABLED)==0u)return geometric;
    float y=p.y+scene.tide.z;
    // Account for the subpixel coverage supplied by jittered reconstruction.
    // Never assume more than a doubling of the sample density.
    float density=scene.oldForward.w>0.?min(2.,float(scene.dims.w)/float(scene.dims.y)):1.;
    float pixel=t*scene.upY.w*2./float(scene.dims.y)*inversesqrt(density);
    vec2 footprint=vec2(pixel,pixel/max(.035,abs(d.y)));
    vec4 field=wavesAt(p.xz,y,footprint);
    float delta=0.;
    if(abs(geometric.y)>.994 && abs(d.y)>.014 && t>.105) {
        float limit=min(.88,t*.17);
        float denom=d.y-dot(d.xz,field.xy);
        float reliable=smoothstep(.025,.10,denom*sign(d.y));
        delta=clamp(field.z/mix(d.y,denom,reliable),-limit,limit);
        delta*=1.-smoothstep(.35,1.75,footprint.y);
        if(abs(delta)>.06){
            vec2 point=p.xz+delta*d.xz;
            vec4 corrected=wavesAt(point,y,footprint);
            float blend=smoothstep(.06,.19,abs(delta));
            denom=d.y-dot(d.xz,corrected.xy);
            float confidence=smoothstep(.025,.10,denom*sign(d.y));
            if(confidence>0.)
                delta=clamp(delta+blend*confidence*clamp((corrected.z-delta*d.y)/denom,-.17,.17),-limit,limit);
            field=mix(field,corrected,blend);
        }
        vec2 stepXZ=delta*d.xz;
        float stepLen=length(stepXZ);
        if(stepLen>.002 && t<24.) {
            float upSign=sign(geometric.y);
            vec3 base=p+vec3(0,upSign*.003,0);
            vec3 horiz=vec3(stepXZ.x,0.,stepXZ.y)/stepLen;
            float probe=stepLen*2.2+.044;
            float clear=solidDistance(base,horiz,probe,1u);
            if(delta<-.004 && t<18.) {
                float lift=min(.18,max(.08,abs(delta*d.y)));
                if(!occludedMask(base,vec3(0,upSign,0),lift,1u))
                    clear=min(clear,solidDistance(p+vec3(0,upSign*lift,0),horiz,probe,1u));
            }
            if(clear<probe) delta*=max(0.,clear-.024)/(probe-.024);
        }
        vec2 local=p.xz+scene.tide.xy;
        if(apron(local)>0. && (openLayer(ivec2(floor(local+delta*d.xz)),y)<0 ||
                dryHull(p+vec3(delta*d.x,0,delta*d.z))))delta=0.;
        p.xz+=delta*d.xz;
        t+=delta;
    }
    velocity=field.w;
    // Limit only the slope along the projected view. Abruptly switching to the
    // flat normal at grazing angles turns whole patches into identical mirrors.
    vec3 tilt=-sign(geometric.y)*vec3(field.x,0,field.y);
    tilt-=geometric*dot(geometric,tilt);
    tilt*=inversesqrt(1.+dot(tilt,tilt)/.36);
    float facing=max(.00001,-dot(d,geometric));
    vec3 tangent=d+geometric*facing;
    float along=dot(tangent,tilt);
    float extra=max(0.,along-.16*facing);
    float remove=extra*extra/(.14*facing+extra);
    return normalize(geometric+tilt-tangent*(remove/max(1e-6,dot(tangent,tangent))));
}
