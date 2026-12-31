// The XZ transforms all wrap after 256 cells, including the shear of
// the smaller banks. Advection is reduced in double precision on the CPU.
float bankHeight(vec2 xz) {
    float regional=noiseAt(vec3(mat2(.5,.25,-.25,.5)*xz,17.));
    float billow=noiseAt(vec3(mat2(1.,-.75,.75,1.)*xz+regional*.48,31.));
    return mix(regional,billow,.42);
}
float fogBody(vec3 p,float footprint,out float sunDepth) {
    bool seaMode=scene.fogOrigin.w>1.5;
    float h=(scene.cloudOrigin.z+p.y-scene.fogLayer.x)/scene.fogLayer.y;
    vec2 xz=scene.fogOrigin.xy+p.xz*scene.fogOrigin.z+vec2(.16,-.07)*h;
    float cloud=bankHeight(xz);
    float cover=scene.fogLayer.z;
    float humid=cloud-.5+(cover-.5)*.95;
    float amount=seaMode?humid+.24:humid-.075;
    sunDepth=0.;
    if(amount<-.30)return 0.;
    vec3 q=vec3(xz.x,1.32*h,xz.y)+vec3(.37,.95,-.31)*cloud;
    vec3 lobes=textureLod(sampler3D(volume,linearRepeat),q*.25+vec3(.53,.07,.24),0.).gba-.48;
    vec3 band=1.-smoothstep(vec3(.42),vec3(1.25),footprint*vec3(1.,2.5,6.));
    float curl=dot(lobes*band,vec3(.36,.21,.115));
    float ceiling=clamp((seaMode?.61:.50)+.91*(cloud-.5)+curl,.12,.94);
    if(seaMode && abs(h-ceiling)<.35 && footprint<.22) {
        vec3 small=textureLod(sampler3D(volume,linearRepeat),q.zxy*1.75+.21,0.).gba-.48;
        float skin=(1.-smoothstep(.15,.35,abs(h-ceiling)))*(1.-smoothstep(.06,.22,footprint));
        ceiling+=skin*dot(small,vec3(.15,.074,.032));
    }
    float depth=ceiling-h;
    float density=smoothstep(-.04,.16,amount+curl)*smoothstep(0.,.15,h)*
                  (1.-smoothstep(.87,1.,h))*smoothstep(-.08,.18,depth);
    sunDepth=max(0.,depth+.08)*density;
    return density*min(1.,cover*5.);
}

float fogAbsorption() {
    float strength=scene.fogLayer.w*(1.-max(0.,scene.orbit.w));
    float sigma=scene.fogOrigin.w>1.5 ? 6.8/scene.fogLayer.y : .005;
    return strength*sigma*(1.+scene.weather.x*.26+scene.weather.y*.34);
}

vec3 fogColor(vec3 d,float shade) {
    float sunY=scene.sun.y,day=daylight(),dusk=twilight();
    float mu=clamp(dot(scene.sun.xyz,d),-1.,1.);
    float front=pow(max(mu,0.),6.);
    float clear=scene.sun.w*(1.-.65*scene.weather.y);
    vec3 night=vec3(.006,.010,.020)*nightBrightness();
    vec3 ambient=mix(night,vec3(.39,.51,.68),day)*mix(.52,1.,clear);
    vec3 light=mix(vec3(.012,.018,.031)*nightBrightness(),vec3(1.12,1.09,.99),day);
    light*=mix(vec3(1.),vec3(1.45,.56,.20),dusk);
    float sun=clear*shade*(.32+.50*smoothstep(-.06,.54,sunY)+.52*front);
    vec3 c=ambient*(.62+.38*shade)+light*sun;
    c+=dusk*clear*vec3(.31,.085,.012)*(.24+.76*front)*(.34+shade);
    return skyChroma(c);
}
