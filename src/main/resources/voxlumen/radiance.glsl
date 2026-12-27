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
    float y=clamp(d.y,0.,1.);
    float cosAzimuth=dot(d.xz,scene.sun.xz)*inversesqrt(max(1e-12,dot(d.xz,d.xz)*dot(scene.sun.xz,scene.sun.xz)));
    vec2 uv=sqrt(clamp(vec2(.5-.5*cosAzimuth,y),vec2(0),vec2(1)))*vec2(SKY_RES-1);
    ivec2 base=min(ivec2(uv),SKY_RES-2);
    vec2 f=uv-vec2(base);
    int i=SKY_BASE+base.y*SKY_RES.x+base.x;
    vec3 scatter=mix(mix(cloudTexel(i),cloudTexel(i+1),f.x),
                     mix(cloudTexel(i+SKY_RES.x),cloudTexel(i+SKY_RES.x+1),f.x),f.y).rgb;
    float day=daylight(), haze=exp2(-5.1*y);
    vec3 night=mix(vec3(.010,.019,.052),vec3(.027,.049,.097),haze);
    float mu=clamp(dot(scene.sun.xyz,d),-1.,1.);
    night+=vec3(.032,.056,.119)*exp2(-57.*(1.+mu))*(1.-smoothstep(-.28,-.04,scene.sun.y));
    vec3 response=mix(vec3(5.8,7.2,10.2),vec3(3.30,5.25,8.95),day*haze);
    vec3 color=scatter*response+night*((1.-day)*(1.-.78*haze*twilight()));
    vec3 overcast=mix(vec3(.009,.014,.027),vec3(.23,.272,.332),day)*(.66+.34*haze);
    vec3 storm=mix(vec3(.004,.007,.017),vec3(.075,.103,.15),day)*(.46+.54*haze);
    return mix(mix(overcast,color,scene.sun.w),storm,scene.weather.y);
}
vec3 normalSky(vec3 d,bool primary,bool waterReflection) {
    if (scene.sky.w<.5) return max(vec3(.005),scene.sky.rgb*scene.sky.rgb*.54);
    vec3 color=skyRadiance(d);
    if(!primary) return color;
    float mu=dot(scene.sun.xyz,d);
    float horizon=smoothstep(-.007,.007,d.y);
    float clear=scene.sun.w*scene.sun.w*horizon;
    vec3 disc=vec3(11.,9.1,6.9)*solarBeam(scene.sun.y+.026);
    color+=disc*(clear*smoothstep(.99947,.99960,mu));
    if(waterReflection && scene.sun.y>0.) {
        float glint=12.*exp2(-1420.*max(0.,1.-mu))+.39*exp2(-104.*max(0.,1.-mu));
        color+=sunEnergy()*glint*clear;
    }
    float moon=smoothstep(.99953,.99965,-mu);
    color+=vec3(1.04,1.26,1.74)*(clear*moon);
    float visibility=(1-smoothstep(-.27,-.07,scene.sun.y))*smoothstep(.025,.32,d.y)*clear;
    if(visibility>0) color+=stars(d)*visibility*(1-moon);
    vec4 c=cloudAt(d);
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
    if(inEnd()) return mix(vec3(.053,.036,.105),vec3(.146,.119,.238),.5-.5*d.y);
    return normalSky(d,primary,waterReflection);
}
vec3 skyLight(vec3 d,bool primary) {return skyLight(d,primary,false);}

// Approximate the low-frequency light lost at the path depth limit with
// the skylight propagated through openings by the section light engine.
// Only illuminated terrain carries this field. A closed room contributes zero.
vec3 diffuseDaylight(float access,float up) {
    // Skylight falls off in discrete steps through an opening. Recover
    // penumbra detail in the weaker steps, with less fill below overhangs.
    float reach=access*mix(1.75,1.,access);
    float amount=reach*daylight()*scene.sky.w*mix(.24,1.,scene.sun.w);
    vec3 tint=mix(vec3(1.,.58,.40),vec3(1.,.80,.70),access);
    return tint*(amount*(1.+.78*min(0.,up)));
}

// Use the same area samples throughout the smoothing range. Resolve filters
// visibility before applying irradiance and albedo, without varying the rays.
float sunVisibility(vec3 p,vec3 n,bool indirect,bool pcf,uint mask,out float intensity) {
    intensity=0;
    if (scene.sky.w<.5 && !inEnd()) return 0;
    vec3 sun=scene.sun.y>=0 ? scene.sun.xyz : -scene.sun.xyz;
    vec3 l=normalize(sun);
    float nl=max(dot(l,n),0);
    if(nl<=0 || scene.sun.w<=0) return 0;
    float visibility=sunDiskVisibilityMask(p,l,indirect,mask);
    intensity=nl*scene.sun.w*scene.sun.w;
    if(pcf || visibility>0)intensity*=cloudTransmission(p,l);
    return visibility;
}
vec3 directSun(vec3 p,vec3 n,bool indirect,uint mask) {
    float intensity;
    float visibility=sunVisibility(p,n,indirect,false,mask,intensity);
    return sunEnergy()*(intensity*visibility);
}
vec3 directSun(vec3 p,vec3 n,bool indirect) {
    return directSun(p,n,indirect,SCENE_MASK);
}

vec3 emitted(Surface hit) {
    float e=float((hit.flags>>8)&15u)/15;
    uint kind=hit.flags&FIRE_KIND;
    if(e==0. || kind==CANDLE)return vec3(0);
    if(kind==TORCH || kind==LOG || kind==LANTERN) {
        // Emission belongs to the hot texels, not the wood or metal frame.
        float hot=smoothstep(.41,.70,max(hit.base.r,max(hit.base.g,hit.base.b)));
        return hit.base*hot*(1.2+e*.66);
    }
    return hit.base*(5.5*e*e);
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
