// Atmosphere table shared by the sky background and distant banks.
vec3 skyWeather(vec4 sky) {
    if(scene.sun.w>=1. && scene.weather.y<=0.)return sky.rgb;
    float day=daylight(),haze=sky.a;
    vec3 overcast=mix(vec3(.003,.005,.010)*nightBrightness(),vec3(.23,.272,.332),day)*(.66+.34*haze);
    vec3 storm=mix(vec3(.002,.003,.006)*nightBrightness(),vec3(.075,.103,.15),day)*(.46+.54*haze);
    float density=atmosphereEnabled()?hazeStrength(molecularDensity()):1.;
    vec3 weather=mix(overcast*(1.-scene.sun.w),storm,scene.weather.y);
    return sky.rgb*(scene.sun.w*(1.-scene.weather.y))+skyChroma(weather)*density;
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
    return skyWeather(sky);
}
