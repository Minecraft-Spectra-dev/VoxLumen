// Inline optics for primary water interfaces. The first event evaluates both
// dielectric branches. Subsequent segments reuse the scene's normal path budget.
vec3 surfaceSun(vec3 p,vec3 n,bool wet,float top,uint mask,bool pcf,vec2 pattern,out vec3 visibility,out float irradiance) {
    float depth=top==DRY?5.:max(0.,top-scene.tide.z-p.y);
    visibility=vec3(0);
    irradiance=0.;
    if(!wet || (scene.water.x&WATER_SUN)==0u || top==DRY) {
        visibility=sunVisibility(p,n,false,pcf,mask,pattern,irradiance);
        vec3 incident=sunEnergy()*(irradiance*visibility);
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
#ifdef SHELTERED
    // Even very dim cached light needs full shading. At the cache edge
    // check the same live sunlight path as the ordinary optical pass.
    if(any(notEqual(intensity,vec3(0))) ||
            (w<1. && reachesSky(entry,scene.sun.xyz,min(scene.forwardFar.w,130.))))needsFullTrace=true;
    return vec3(0);
#else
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
                beamFilter(p,beam,t,sunRayMask(mask)) : vec3(0);
        if(any(greaterThan(visible,vec3(0))))
            visible*=terrainShadow(entry,scene.sun.xyz) ? vec3(0)
                    : beamFilter(entry+beam*.004,scene.sun.xyz,sunRayExtent(entry,scene.sun.xyz),sunRayMask(mask));
        intensity=mix(visible,intensity,w);
    }
    float trans=cloudTransmission(entry,scene.sun.xyz);
    vec3 light=sunEnergy()*extinctionOver(t)*(nl*intensity*sunStrength()*trans);
    if(any(greaterThan(intensity,vec3(.001))) && w>0. && causticStrength()>0. && (scene.water.x&WIND_ENABLED)!=0u)
        light*=caustics(local,top,depth,beam,length(p),w);
    return light;
#endif
}
vec3 surfaceSun(vec3 p,vec3 n,bool wet,float top,uint mask) {
    vec3 visibility;
    float irradiance;
    return surfaceSun(p,n,wet,top,mask,false,vec2(0),visibility,irradiance);
}
vec3 surfaceSun(vec3 p,vec3 n,bool wet,float top) {
    return surfaceSun(p,n,wet,top,SCENE_MASK);
}

// Scattering redistributes available light. Near the eye use the cached
// sky probes, then fade to the actual water face's interpolated skylight.
// A sealed pool can still receive local lights through water_volume.comp.
vec3 waterAmbient(vec3 origin,float top,float surfaceAccess,float dy,float len,vec3 trans) {
    if(scene.sky.w<.5 || top==DRY)return vec3(0);
    vec3 visible=vec3(skyReach(surfaceAccess));
    if((scene.water.x&LOCAL_WATER)!=0u) {
        vec2 local=origin.xz+scene.tide.xy;
        float w=apron(local);
        if(w>0.)visible=mix(visible,surfaceSky(local,top),w);
    }
    float depth=max(0.,top-scene.tide.z-origin.y);
    // A broad sky lobe survives outside the direct solar shafts. The
    // diffuse downward path is longer than a vertical beam. Apply the
    // view path exactly once in throughWater, including after reflection.
    float illumination=mix(.019*nightBrightness(),1.,daylight())*mix(.54,1.,scene.sun.w);
    // Diffuse sky and the directed beam have independent source terms.
    // A low green backscatter keeps the blue depth gradient visible when
    // the solar contribution is reconstructed on top of this integral.
    vec3 ambient=vec3(.0036,.039,.076);
    if(scene.volumeLight.w==0. || scene.volumeLight.x==0.)
        ambient+=vec3(.003,.028,.052)*(1.-smoothstep(0.,3.65,depth));
    // Integrate exp(-k*t) times sky transmission exp(-k*m*(depth-dy*t)).
    // Endpoints stay bounded when looking up into the waterline. At m*dy
    // close to 1 the integral tends to k*len times the incident light.
    const float m=1.15;
    vec3 a=exp(-extinction*(m*depth));
    float end=dy>0. && dy*len>depth ? depth/dy : len;
    float farDepth=max(0.,depth-dy*end);
    vec3 b=exp(-extinction*(end+m*farDepth));
    float shift=1.-m*dy;
    vec3 integral=abs(shift)<.004 ? .5*(a+b)*(extinction*end) : (a-b)/shift;
    return ambient*(visible*illumination)*clamp(integral,vec3(0),vec3(1)-trans);
}
vec3 waterAmbient(vec3 origin,float top,float surfaceAccess) {
    return waterAmbient(origin,top,surfaceAccess,0.,256.,vec3(0));
}

// Integrate all wet segments. Keep the first visible one for the spatially
// varying shaft pass, and never extend absorption into air or transparent glass.
void throughWater(vec3 origin,vec3 direction,float len,float top,float surfaceAccess,bool representativeRay,
                  inout vec3 direct,inout vec3 weight,inout vec2 guide,inout uvec4 path) {
    vec3 trans=extinctionOver(len);
    direct+=weight*waterAmbient(origin,top,surfaceAccess,direction.y,len,trans);
    if((scene.water.x&WATER_SCATTER)!=0u && guide.x==0. && len>.012 &&
       all(lessThan(abs(origin),vec3(65000.))) &&
       (top!=DRY || scene.mode.w==IN_WATER || (scene.lightCount>0. && scene.volumeLight.y>0.))) {
        guide=vec2(min(24.,len),luma(weight));
        if(representativeRay)path=encodeWaterPath(origin,direction,guide.x,top==DRY?-4096.:top-scene.tide.z);
    }
    weight*=trans;
}

#ifndef SUBMERGED_RECEIVER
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
void aeration(vec3 p,vec3 n,uint pixel,float access,float farFoam,inout vec3 direct,inout vec3 weight) {
    vec2 local=p.xz+scene.tide.xy;
    float y=scene.tide.z+p.y;
    float fade=(scene.water.x&RIPPLES)!=0u?apron(local):0.;
    float foam=farFoam;
    if(fade>0. && openLayer(ivec2(floor(local)),y)>=0){
        vec2 q=local*SUB-.5,f=fract(q);
        ivec2 a=ivec2(floor(q));
        foam+=fade*mix(mix(foamTap(a,y),foamTap(a+ivec2(1,0),y),f.x),
                       mix(foamTap(a+ivec2(0,1),y),foamTap(a+1,y),f.x),f.y);
    }
    // Higher gain raises wave amplitudes linearly. Aeration saturates much
    // sooner, particularly close to a first-person swimmer's eyes.
    float energy=foam*(2.*scene.interactionStrength/(1.+scene.interactionStrength));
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
    vec3 sky=vec3(skyReach(access));
    if(fade>0.)sky=mix(sky,surfaceSky(local,y),farFoam>0.?fade:1.);
    vec3 light=sky*scene.sky.w*mix(vec3(.002,.0035,.006)*nightBrightness(),vec3(.206,.281,.351),daylight());
    light+=directSun(samplePos,foamN,false)*.76;
#ifdef SHELTERED
    if(scene.lightCount>0. && lightRange(samplePos).y>0u){needsFullTrace=true;return;}
#else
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
#endif
// Correct the hardware hit against a local tangent to the displaced wave. Intersect
// a second tangent for long grazing rays. Launch secondary rays from the corresponding
// point on the static carrier, with its geometric normal controlling the side.
vec3 waveHit(inout vec3 p,vec3 d,vec3 geometric,inout float t,out float velocity,out float farFoam){
    velocity=0.;
    farFoam=0.;
    if(abs(geometric.y)<.72 || (scene.water.x&WATER_ENABLED)==0u)return geometric;
    float y=p.y+scene.tide.z;
    // Account for the subpixel coverage supplied by jittered reconstruction.
    // Never assume more than a doubling of the sample density.
    float density=scene.oldForward.w>0.?min(2.,float(scene.dims.w)/float(scene.dims.y)):1.;
    float pixel=t*scene.upY.w*2./float(scene.dims.y)*inversesqrt(density);
    vec2 footprint=vec2(pixel,pixel/max(.035,abs(d.y)));
    vec4 field=wavesAt(p.xz,y,footprint,farFoam);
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
            float nextFoam;
            vec4 corrected=wavesAt(point,y,footprint,nextFoam);
            corrected.xyz*=amplitude;
            float blend=smoothstep(.06,.19,abs(delta));
            denom=d.y-dot(d.xz,corrected.xy);
            float confidence=smoothstep(.025,.10,denom*sign(d.y));
            if(confidence>0.)
                delta=clamp(delta+blend*confidence*clamp((corrected.z-delta*d.y)/denom,-.17,.17),-limit,limit);
            field=mix(field,corrected,blend);
            farFoam=mix(farFoam,nextFoam,blend);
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
        if(scene.water.y>0u && apron(local)>0. && (openLayer(ivec2(floor(local+delta*d.xz)),y)<0 ||
                dryHull(p+vec3(delta*d.x,0,delta*d.z))))delta=0.;
        p.xz+=delta*d.xz;
        t+=delta;
    }
    velocity=field.w;
    if(scene.weather.w>0. && geometric.y>.99 && (scene.water.x&WIND_ENABLED)!=0u)
        field.xy+=rainSlope(p,footprint.y)*scene.waveStrength;
    return waveNormal(geometric,d,field.xy);
}
