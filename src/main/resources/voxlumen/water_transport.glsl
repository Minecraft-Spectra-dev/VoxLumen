// Inline optics for primary water interfaces. The first event evaluates both
// dielectric branches. Subsequent segments reuse the scene's normal path budget.
vec3 irradianceTap(ivec2 p,int depth){
    uint rgb=sea.focus[focusIndex(p,depth)];
    return vec3((uvec3(rgb)>>uvec3(0,10,20))&1023u)/128.;
}
vec3 focusAt(vec2 q,int depth){
    ivec2 p=ivec2(floor(q));vec2 f=fract(q);
    return mix(mix(irradianceTap(p,depth),irradianceTap(p+ivec2(1,0),depth),f.x),
               mix(irradianceTap(p+ivec2(0,1),depth),irradianceTap(p+1,depth),f.x),f.y);
}
vec3 caustics(vec2 local,float top,float depth,vec3 beam,float distanceToEye,float fade){
    float weight=fade*smoothstep(.06,.84,depth)*(1.-smoothstep(3.,10.,depth));
    // Integer turns keep the rotated projection continuous across band wraps.
    vec3 band=sea.bands[1].xyz;
    float footprint=2.*scene.upY.w*distanceToEye*band.z*4.8*FOCUS/float(scene.dims.y);
    weight*=1.-smoothstep(.7,2.5,footprint);
    if(weight<=0.)return vec3(1);
    int layer=openLayer(ivec2(floor(local)),top);
    if(layer<0)return vec3(1);
    // Undo the large-wave deflection before looking up the fine-wave field.
    // This is the submerged hit projected towards the sun, independent of view direction.
    vec4 wave=wake(local,layer);
    vec3 n=normalize(vec3(-wave.x,1.,-wave.y));
    vec3 ray=refract(-scene.waterSun,n,ETA);
    float span=min(depth,3.);
    vec2 shift=ray.xz*((span+wave.z)/max(.28,-ray.y))+beam.xz*(span/beam.y);
    vec2 warp=wave.xy*inversesqrt(1.+dot(wave.xy,wave.xy)/.012);
    vec2 entry=local-scene.tide.xy-shift;
    // Fragments of the much broader wind band displace the capillary folds.
    // Use integer wind periods here too, including at negative coordinates.
    vec4 wind=windSample(fract(entry*band.z+band.xy)*WIND,4);
    vec2 uv=(entry-1.92*warp+3.9*wind.xy)*band.z+band.xy;
    vec3 swell=sea.bands[0].xyz;
    vec2 drift=windSample(fract(entry*swell.z+swell.xy)*WIND,0).xy;
    vec2 q=fract(mat2(4.,2.,-1.,3.)*uv+drift*1.55)*FOCUS-.5;
    float blend=smoothstep(.9,2.4,depth);
    vec3 focus=blend<1.?focusAt(q,0):vec3(0);
    if(blend>0.)focus=mix(focus,focusAt(q,1),blend);
    float gust=smoothstep(-.013,.009,wind.z);
    return mix(vec3(1),focus,causticStrength()*weight*(.53+.47*gust));
}
vec3 surfaceSun(vec3 p,vec3 n,bool wet,float top,uint mask) {
    float depth=top==DRY?5.:max(0.,top-scene.tide.z-p.y);
    if(!wet || (scene.water.x&WATER_SUN)==0u || top==DRY) {
        vec3 incident=directSun(p,n,false,mask);
        return wet?incident*extinctionOver(depth):incident;
    }
    vec3 beam=sunlightDirection();
    float nl=dot(n,beam);
    if(nl<=0.)return vec3(0);
    float t=depth/beam.y;
    vec3 entry=p+beam*t;
    vec2 local=entry.xz+scene.tide.xy;
    float w=apron(local);
    vec4 cached=w>0.?sunAccess(local,top,t,n/nl):vec4(0);
    vec3 intensity=cached.rgb;
    if(any(greaterThan(intensity,vec3(.001)))) {
        // Reuse the live actor test to include static submerged panes only
        // where the cached ray could have crossed one. Sky tint is cached.
        uint liveMask=(mask&SELF_MASK)!=0u ? 4u : WORLD_MASK;
        float aboveLimit=min(scene.forwardFar.w,64.);
        // Equipment and scaled player models can extend beyond a fixed
        // eye-centered sphere. Only skip a genuinely empty actor mask.
        bool skipActors=liveMask==4u && (scene.water.x&NO_WORLD_ACTORS)!=0u;
        uint belowMask=(skipActors?0u:liveMask)|(cached.a>0.?8u:0u);
        if(belowMask!=0u) intensity*=beamFilter(p,beam,t,belowMask);
        if(!skipActors && any(greaterThan(intensity,vec3(.001))) &&
           occludedMask(entry+beam*.004,scene.sun.xyz,aboveLimit,liveMask))
            intensity=vec3(0);
    }
    if(w<1.) {
        // At the edge of the water cache the live ray needs the same
        // missing-roof test as the cached sunlight.
        vec3 visible=reachesSky(entry,scene.sun.xyz,min(scene.forwardFar.w,130.)) ?
                beamFilter(p,beam,t,mask) : vec3(0);
        if(any(greaterThan(visible,vec3(0))))
            visible*=beamFilter(entry+beam*.004,scene.sun.xyz,min(scene.forwardFar.w,130.),mask);
        intensity=mix(visible,intensity,w);
    }
    float trans=cloudTransmission(entry,scene.sun.xyz);
    vec3 light=sunEnergy()*extinctionOver(t)*(nl*intensity*sunStrength()*trans);
    if(any(greaterThan(intensity,vec3(.001))) && w>0. && causticStrength()>0. && (scene.water.x&WIND_ENABLED)!=0u)
        light*=caustics(local,top,depth,beam,length(p),w);
    return light;
}
vec3 surfaceSun(vec3 p,vec3 n,bool wet,float top) {
    return surfaceSun(p,n,wet,top,SCENE_MASK);
}

// Scattering redistributes available light. Near the eye use the cached
// sky probes, then fade to the actual water face's interpolated skylight.
// A sealed pool can still receive local lights through water_volume.comp.
vec3 waterAmbient(vec3 origin,float top,float surfaceAccess) {
    if(scene.sky.w<.5 || top==DRY)return vec3(0);
    vec3 visible=vec3(skyReach(surfaceAccess));
    if((scene.water.x&LOCAL_WATER)!=0u) {
        vec2 local=origin.xz+scene.tide.xy;
        float w=apron(local);
        if(w>0.)visible=mix(visible,surfaceSky(local,top),w);
    }
    float depth=max(0.,top-scene.tide.z-origin.y-3.);
    float illumination=mix(.024*nightBrightness(),1.,daylight())*mix(.48,1.,scene.sun.w);
    return vec3(.006,.066,.102)*(visible*illumination*exp(-.072*depth));
}

// Integrate all wet segments. Keep the first visible one for the spatially
// varying shaft pass, and never extend absorption into air or transparent glass.
void throughWater(vec3 origin,vec3 direction,float len,float top,float surfaceAccess,bool representativeRay,
                  inout vec3 direct,inout vec3 weight,inout vec2 guide,inout uvec4 path) {
    vec3 trans=extinctionOver(len);
    vec3 fog=waterAmbient(origin,top,surfaceAccess);
    direct+=weight*fog*(1.-trans);
    if((scene.water.x&WATER_SCATTER)!=0u && guide.x==0. && len>.012 &&
       (top!=DRY || (scene.lightCount>0. && scene.volumeLight.y>0.))) {
        guide=vec2(min(24.,len),luma(weight));
        if(representativeRay)path=encodeWaterPath(origin,direction,guide.x,top==DRY?-4096.:top-scene.tide.z);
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
// Domain-warped cellular seafoam with energy-dependent lacy breakup.
// Uses smooth bilinear sky and live per-pixel lighting so wakes never show
// cached 1/6-block shadow staircases or static polka-dot blotches.
void aeration(vec3 p,vec3 n,uint pixel,inout vec3 direct,inout vec3 weight) {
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
    if(energy<.05)return;
    float dist=length(p);
    float detailFade=1.-smoothstep(4.,22.,dist);
    vec2 warped=local+n.xz*.11;
    vec2 warp=vec2(
        noiseAt(vec3(warped*4.2,y*.5))-.5,
        noiseAt(vec3(warped*4.2+vec2(17.3,9.1),y*.5+4.7))-.5);
    vec2 uv1=(warped+warp*.085)*13.5;
    // Rotate the second cellular octave by ~37 deg so foam forms an isotropic open net.
    vec2 uv2=mat2(.8,-.6,.6,.8)*(warped+warp*.06)*27.5;
    float patchMask=noiseAt(vec3((warped+warp*.12)*3.8,y+1.2));
    float r1=1.-abs(noiseAt(vec3(uv1,y+.25))*2.-1.);
    r1=r1*r1*r1;
    float r2=1.-abs(noiseAt(vec3(uv2,y+3.1))*2.-1.);
    r2*=r2;
    float micro=detailFade>.02?noiseAt(vec3((warped+warp*.04)*48.,y+7.4)):.5;
    float e=smoothstep(.05,.94,energy);
    float web=max(r1*.88,r2*.62)*(.48+.52*patchMask);
    float fizz=smoothstep(.54,.90,micro)*(.32+.68*r2)*detailFade;
    float cutoff=mix(.60,.18,e);
    float soft=.20+.10*(1.-detailFade);
    float strands=smoothstep(cutoff,cutoff+soft,web+fizz*.34);
    // Break smooth close-up ridge ribbons into fine frothy micro-bubbles.
    strands*=mix(1.,.64+.52*smoothstep(.20,.82,micro),detailFade*.80);
    float core=smoothstep(.55,.98,e)*smoothstep(.34,.80,r1*.45+r2*.35+micro*.20)*.24;
    float subsurface=smoothstep(.16,.92,e)*(.35+.65*patchMask)*.09;
    float closeUp=1.-smoothstep(.8,7.5,dist*dist);
    float whiteFoam=clamp(strands*mix(.50,.20,closeUp)+fizz*mix(.18,.13,closeUp)*e+core*mix(.85,.28,closeUp),0.,.56);
    float amount=clamp((whiteFoam+subsurface*mix(1.,.35,closeUp))*smoothstep(.04,.32,e),0.,.62);
    if(amount<.002)return;
    vec3 foamN=normalize(mix(vec3(0,1,0),n,.48));
    vec3 samplePos=p+vec3(0,.006,0);
    vec3 sky=surfaceSky(local,y);
    vec3 light=sky*scene.sky.w*mix(vec3(.002,.0035,.006)*nightBrightness(),vec3(.206,.281,.351),daylight());
    light+=directSun(samplePos,foamN,false)*.76;
#ifndef SHORE_PASS
    if(scene.lightCount>0.)light+=localLight(samplePos,foamN,pixel,false)*.85;
#endif
    float surfaceRatio=whiteFoam/max(.001,whiteFoam+subsurface);
    vec3 tint=mix(vec3(.58,.86,.92),vec3(.96,.99,1.),surfaceRatio);
    direct+=weight*amount*tint*light;
    weight*=1.-amount;
}
// Colour only the transmitted branch. The reflected shore keeps its own light.
void pixelWater(vec3 p,vec3 ray,vec3 base,float access,float crest,inout vec3 direct,inout vec3 weight) {
    float facing=smoothstep(.015,.36,-ray.y);
    float light=skyReach(access)*scene.sky.w*mix(.016*nightBrightness(),1.,daylight())*mix(.42,1.,scene.sun.w);
    float amount=(.018+.54*crest)*facing;
    vec3 tint=mix(vec3(.095,.92,.96),sqrt(base),.23);
    if(scene.cloudOrigin.w>0. && scene.sun.y>0.) light*=cloudTransmission(p,scene.sun.xyz);
    direct+=weight*amount*light*tint;
    weight*=(1.-amount)*mix(vec3(1.),vec3(.62,.99,.94),facing);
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
    // Calm the optical surface without changing the water simulation or caustic cache.
    float amplitude=vanillaWater() && geometric.y>.72?.42:1.;
    field.xyz*=amplitude;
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
            corrected.xyz*=amplitude;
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
    if(scene.weather.w>0. && geometric.y>.99 && (scene.water.x&WIND_ENABLED)!=0u)
        field.xy+=rainSlope(p,footprint.y)*scene.waveStrength;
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
