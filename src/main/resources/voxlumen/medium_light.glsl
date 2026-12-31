// Irradiance divided by pi. Three equal-area cosine rings, two azimuths
// each. Sample off the solar meridian: direct sunlight is integrated separately.
vec3 diffuseDome() {
    vec4 low=cloudTexel(56*SKY_RES.x+35)+cloudTexel(56*SKY_RES.x+117);
    vec4 middle=cloudTexel(69*SKY_RES.x+55)+cloudTexel(69*SKY_RES.x+108);
    vec4 high=cloudTexel(76*SKY_RES.x+26)+cloudTexel(76*SKY_RES.x+121);
    return skyWeather((low+middle+high)*(1./6.));
}

vec3 mediumDirection() {
    return scene.sun.y>-.12?scene.sun.xyz:-scene.sun.xyz;
}
vec3 mediumBeam(float altitude) {
    float u=sqrt(max(0.,(altitude-60.)*.001-.02))*(.25*float(BEAM_COUNT-1));
    int i=min(int(u),BEAM_COUNT-2);
    vec3 sun=mix(cloudTexel(BEAM_BASE+i).rgb,cloudTexel(BEAM_BASE+i+1).rgb,min(1.,u-float(i)));
    float moon=smoothstep(.12,.32,-scene.sun.y)*nightBrightness();
    return skyChroma((sun*vec3(1.72,1.78,1.92)+vec3(.028,.039,.072)*moon)*scene.sun.w);
}

// Henyey-Greenstein relative to isotropic scattering (4*pi*phase).
float dropletPhase(float mu,float g) {
    float v=max(.001,1.+g*g-2.*g*mu);
    return (1.-g*g)/(v*sqrt(v));
}
struct MediumLight {
    vec3 sky;
    vec3 beam;
    vec2 phase;
};
MediumLight mediumLight(vec3 d,float height,vec3 dome) {
    float mu=clamp(dot(d,mediumDirection()),-1.,1.);
    // The secondary lobe accounts for light reflected at droplet surfaces.
    // Repeated scattering broadens the distribution and loses directionality.
    float first=.53*dropletPhase(mu,.53)+.39*dropletPhase(mu,-.26)+.08*dropletPhase(mu,.81);
    float multiple=mix(1.,dropletPhase(mu,.26),.55);
    return MediumLight(dome,mediumBeam(height),vec2(first,multiple));
}
