// A sphere through a jittered 3-D grid avoids poles and cube-face seams. Hash
// only the cell, never screen coordinates or the path tracer's random state.
vec3 stars(vec3 d) {
    vec3 q=d*69.0+vec3(80.3,84.7,91.1);
    uvec3 cell=uvec3(floor(q));
    uint key=cell.x*1597334677u ^ cell.y*3812015801u ^ cell.z*2798796415u;
    key=((key^(key>>16))*2246822519u);
    key=((key^(key>>13))*3266489917u);
    key^=key>>16;
    vec3 delta=fract(q)-(.22+.56*vec3(uvec3(key,key>>8,key>>16)&255u)/255.0);
    float dist2=dot(delta,delta);
    if(dist2>=.0484) return vec3(0);
    float magnitude=float(key>>24)/255.0;
    float bright=magnitude*magnitude*magnitude;
    float px=min(.14,69.0*scene.upY.w/float(scene.dims.y));
    float size=.035+.048*bright;
    float variance=px*px+size*size;
    float falloff=exp2(-1.44*dist2/variance)*(1-smoothstep(.028,.0484,dist2));
    vec3 tint=mix(vec3(.62,.76,1),vec3(1,.84,.63),float((key*178391u)>>24)/255.0);
    return tint*(.31+2.16*bright)*falloff*(size*size/variance);
}
vec3 skyRadiance(vec3 d){
    float cosAzimuth=dot(d.xz,scene.sun.xz)*inversesqrt(max(1e-12,dot(d.xz,d.xz)*dot(scene.sun.xz,scene.sun.xz)));
    vec2 scale=vec2(SKY_RES.x-1,d.y<0.?-SKY_HORIZON:float(SKY_RES.y-1)-SKY_HORIZON);
    vec2 uv=sqrt(clamp(vec2(.5-.5*cosAzimuth,abs(d.y)),vec2(0),vec2(1)))*scale+vec2(0,SKY_HORIZON);
    ivec2 base=min(ivec2(uv),SKY_RES-2);
    vec2 f=uv-vec2(base);
    int i=SKY_BASE+base.y*SKY_RES.x+base.x;
    vec4 sky=mix(mix(cloudTexel(i),cloudTexel(i+1),f.x),
                 mix(cloudTexel(i+SKY_RES.x),cloudTexel(i+SKY_RES.x+1),f.x),f.y);
    if(scene.sun.w>=1. && scene.weather.y<=0.)return sky.rgb;
    float day=daylight(),haze=sky.a;
    vec3 overcast=mix(vec3(.003,.005,.010)*nightBrightness(),vec3(.23,.272,.332),day)*(.66+.34*haze);
    vec3 storm=mix(vec3(.002,.003,.006)*nightBrightness(),vec3(.075,.103,.15),day)*(.46+.54*haze);
    float density=atmosphereEnabled()?hazeStrength(molecularDensity()):1.;
    vec3 weather=mix(overcast*(1.-scene.sun.w),storm,scene.weather.y);
    return sky.rgb*(scene.sun.w*(1.-scene.weather.y))+skyChroma(weather)*density;
}
// Keep the corona in the sun's tangent plane, including in reflected views.
// The orbital plane contains world X. Crossing with X stays stable at noon.
float solarRays(vec3 d,float r2,float pixel) {
    vec3 axis=normalize(vec3(0.,scene.sun.z,-scene.sun.y));
    vec2 p=vec2(dot(d,cross(scene.sun.xyz,axis)),dot(d,axis));
    // Offset the four long and four short rays from the horizontal lens flare.
    vec2 q=abs(mat2(.96,-.28,.28,.96)*p);
    vec2 offset=vec2(min(q.x,q.y),.707107*abs(q.x-q.y));
    // Broaden subpixel streaks without increasing their integrated energy.
    float width2=.000006+.0003*r2;
    float filtered=width2+pixel*pixel;
    vec2 streaks=exp2(-vec2(310.,650.)*r2)/(1.+offset*offset/filtered);
    return dot(streaks,vec2(1.95,1.22))*sqrt(width2/filtered)*smoothstep(.00018,.00053,r2);
}
vec3 normalSky(vec3 d,bool primary,bool waterReflection) {
    if (scene.sky.w<.5) return max(vec3(.005),scene.sky.rgb*scene.sky.rgb*.54);
    vec3 color=skyRadiance(d);
    if(!primary) return color;
    float mu=clamp(dot(scene.sun.xyz,d),-1.,1.);
    float horizon=smoothstep(-.007,.007,d.y);
    float clear=scene.sun.w*scene.sun.w*horizon;
    // Resolve the bright core at pixel resolution. The table covers the
    // broader aureole, but cannot resolve a sharp disc close to the zenith.
    const float radius=.021;
    float r2=2.*(1.-mu);
    float pixel=min(.009,max(scene.rightX.w/float(scene.dims.x),scene.upY.w/float(scene.dims.y)));
    float aa=2.*radius*pixel;
    float disc=1.-smoothstep(radius*radius-aa,radius*radius+aa,r2);
    float limb2=max(0.,1.-r2/(radius*radius));
    vec3 surface=vec3(9.,7.8,6.1)*(.45+.55*sqrt(limb2));
    float core=1./(1.+830.*r2);
    // The aureole remains visible with local volume scattering disabled.
    // Keep the solar disc independent of both the halo slider and haze.
    float halo=atmosphereEnabled()?sunHalo()*(.65+.35*hazeStrength(airDensity()))*(1.-scene.weather.y):0.;
    float outer=1./(1.+65.*r2);
    vec3 glow=vec3(3.8,3.3,2.7)*(core*core+.38*outer*outer);
    // Stay inside the sky tiles refreshed every frame. Retain the low sun's
    // existing colours, then reveal a pearl centre and a warmer, darker limb.
    if(r2<.0064 && scene.sun.y>.08 && clear>0.) {
        float day=smoothstep(.08,.34,scene.sun.y);
        vec3 noon=vec3(3.,1.1,.3)+vec3(9.,10.,10.)*(limb2*limb2);
        surface=mix(surface,noon,day);
        float fade=day*(1.-smoothstep(.0025,.0064,r2));
        glow*=1.-vec3(.07,.39,.96)*(core*fade);
        glow+=vec3(1.,.96,.885)*(fade*solarRays(d,r2,pixel));
    }
    vec3 sun=solarBeam(scene.sun.y+.026)*clear;
    color+=sun*(surface*disc+halo*glow);
    if(waterReflection && scene.sun.y>0.) {
        float glint=12.*exp2(-1420.*max(0.,1.-mu))+.39*exp2(-104.*max(0.,1.-mu));
        color+=sunEnergy()*glint*clear;
    }
    float moon=smoothstep(.99953,.99965,-mu);
    color+=vec3(1.04,1.26,1.74)*(clear*moon);
    float visibility=(1-smoothstep(-.27,-.07,scene.sun.y))*smoothstep(.025,.32,d.y)*clear;
    if(visibility>0) color+=stars(d)*visibility*(1-moon);
    vec4 c=viewClouds(d,waterReflection);
    return color*(1-c.a)+c.rgb+lightningSky(d);
}
vec3 skyLight(vec3 d,bool primary,bool waterReflection) {
#ifdef ORBITAL_SKY
    if(primary) {
        vec3 orbital=orbitalSky(d,inEnd());
        if(inEnd() || scene.orbit.w>=1.) return orbital;
        return mix(normalSky(d,true,waterReflection),orbital,scene.orbit.w);
    }
#endif
    // Fog and diffuse bounces sample a broad lobe, without tracing individual rocks.
    if(inEnd()) return mix(vec3(.053,.036,.105),vec3(.146,.119,.238),.5-.5*d.y)*endLightScale();
    return normalSky(d,primary,waterReflection);
}
vec3 skyLight(vec3 d,bool primary) {return skyLight(d,primary,false);}

// Suppress the weakest propagated skylight step, then fade in smoothly
// to prevent interpolated corner values from lighting a whole dark face.
float skyReach(float access) {
    return access*access*(1.5-.5*access)*smoothstep(1./15.,2./15.,access);
}
// A low-frequency estimate of the daylight lost at the diffuse path limit.
vec3 diffuseDaylight(float access,float up) {
    float amount=skyReach(access)*daylight()*scene.sky.w*mix(.24,1.,scene.sun.w)*fillLightStrength();
    vec3 tint=mix(vec3(1.,.48,.29),vec3(1.,.77,.65),access);
    return tint*(amount*(1.+.82*min(0.,up)));
}

// Use the same area samples throughout the smoothing range. Resolve filters
// visibility before applying irradiance and albedo, without varying the rays.
vec3 sunVisibility(vec3 p,vec3 n,bool indirect,bool pcf,uint mask,out float intensity) {
    intensity=0;
    if (scene.sky.w<.5 && !inEnd()) return vec3(0);
    vec3 sun=scene.sun.y>=0 ? scene.sun.xyz : -scene.sun.xyz;
    vec3 l=normalize(sun);
    float nl=max(dot(l,n),0);
    if(nl<=0 || scene.sun.w<=0) return vec3(0);
    vec3 visibility=sunDiskVisibilityMask(p,l,indirect,mask);
    intensity=nl*scene.sun.w*scene.sun.w;
    if(pcf || any(greaterThan(visibility,vec3(0))))intensity*=cloudTransmission(p,l);
    return visibility;
}
vec3 directSun(vec3 p,vec3 n,bool indirect,uint mask) {
    float intensity;
    vec3 visibility=sunVisibility(p,n,indirect,false,mask,intensity);
    return sunEnergy()*(intensity*visibility);
}
vec3 directSun(vec3 p,vec3 n,bool indirect) {
    return directSun(p,n,indirect,SCENE_MASK);
}

bool hasGlowMask(uint flags) { return (flags&(GLASS|(31u<<24)))==(3u<<27); }

// Work in the sampled linear albedo, including pack textures and their mips.
// Reject low-chroma stone, but keep the pale highlights on bright crystals.
// Netherrack is saturated red even away from the gold, so red-dominant
// texels must also be brighter than the host rock.
float mineralMask(vec3 base) {
    float peak=max(base.r,max(base.g,base.b));
    float chroma=peak-min(base.r,min(base.g,base.b));
    float pigment=smoothstep(.43,.68,chroma/max(.001,peak));
    float highlight=smoothstep(.78,.95,peak)*smoothstep(.08,.24,chroma);
    float cutoff=.1+.2*smoothstep(.01,.11,base.r-max(base.g,base.b));
    return max(pigment,highlight)*smoothstep(cutoff,cutoff+.18,peak);
}
// The two faces of one Nether block share a single alpha. Transmission
// through the pair is 1-alpha, with no refraction or medium change.
float portalTransmission(Surface hit) { return sqrt(max(0.,1.-hit.alpha)); }
float beamTransmission(Surface hit) {
    return (hit.flags&OVERLAY_MASK)==BEAM_CORE?0.:1.-.45*hit.alpha;
}
vec3 builtinEmission(Surface hit) {
    if(beaconBeam(hit.flags))return hit.base*((hit.flags&OVERLAY_MASK)==BEAM_CORE?6.:2.*hit.alpha);
    uint portal=hit.flags&PORTAL_KIND;
    if(portal==END_PORTAL)return hit.base*portalGlow();
    if(portal==NETHER_PORTAL)return hit.base*(1.55*portalGlow()*(1.-portalTransmission(hit)));
    float e=float((hit.flags>>8)&15u)/15;
    if((hit.flags&(GLASS|BERRIES))==BERRIES) {
        // A LabPBR specular companion supplies its own per-texel emission.
        // The vanilla fallback separates ripe orange/yellow flesh from stems.
        if(hit.lab.r>=0.)return vec3(0);
        float ripe=smoothstep(.20,.31,hit.base.r)*smoothstep(.015,.065,hit.base.r-hit.base.g)
                  *smoothstep(.012,.045,hit.base.g-hit.base.b);
        return hit.base*(5.5*e*e*ripe);
    }
    if(hasGlowMask(hit.flags)) {
        if((hit.flags&(DYNAMIC|PARTICLE))==(DYNAMIC|PARTICLE))
            return hit.base*(particleGlow()*hit.alpha*1.65*e);
        // Activated redstone retains its block emission, confined to the veins.
        return hit.base*(mineralMask(hit.base)*(.68*oreGlow()+5.5*e*e));
    }
    uint kind=hit.flags&FIRE_KIND;
    if(e==0. || kind==CANDLE)return vec3(0);
    if(kind==TORCH || kind==LOG || kind==LANTERN) {
        // Emission belongs to the hot texels, not the wood or metal frame.
        float hot=smoothstep(.41,.70,max(hit.base.r,max(hit.base.g,hit.base.b)));
        return hit.base*hot*(1.2+e*.66);
    }
    return hit.base*(5.5*e*e);
}
vec3 emitted(Surface hit) {
    return max(builtinEmission(hit),hit.base*(5.5*hit.lab.a));
}

// Track one optical medium at a time. The tag on the EXIT face tells us
// where the ray goes, even for a window with air on one side and water on
// the other. Thin meshes (e.g. waterlogged panes) retain their host medium.
const uint WET_PANE=4u;
uint destination(Surface hit,uint medium) {
    if((hit.flags&WATER)!=0u)return medium==IN_WATER?IN_AIR:IN_WATER;
    uint outside=hit.waterline>=0.?IN_WATER:IN_AIR;
    if((hit.flags&ICE)!=0u) {
        if((hit.flags&ICE_GLASS)!=0u)return medium==IN_ICE?IN_GLASS:IN_ICE;
        return medium==IN_ICE?outside:IN_ICE;
    }
    if((hit.flags&(DYNAMIC|FULL_GLASS))==FULL_GLASS)return medium==IN_GLASS?outside:IN_GLASS;
    if(medium==WET_PANE)return IN_WATER;
    if(medium==IN_GLASS)return IN_AIR;
    return medium==IN_WATER?WET_PANE:IN_GLASS;
}
float ior(uint medium) {
    return medium==IN_AIR?1.:medium==IN_WATER?1.333:medium==IN_ICE?1.31:1.49;
}

const vec3 iceExtinction=vec3(.62,.46,.35);
