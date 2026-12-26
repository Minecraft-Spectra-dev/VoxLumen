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
        vec2 local=p.xz+scene.tide.xy;
        if(apron(local)>0. && layerAt(ivec2(floor(local+delta*d.xz)),y)<0)delta=0.;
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
