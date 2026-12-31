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
    float amount=seaMode?humid+.19:humid-.075;
    sunDepth=0.;
    if(amount<-.30)return 0.;
    vec3 q=vec3(xz.x,1.32*h,xz.y)+vec3(.37,.95,-.31)*cloud;
    vec3 lobes=textureLod(sampler3D(volume,linearRepeat),q*.25+vec3(.53,.07,.24),0.).gba-.48;
    vec3 band=1.-smoothstep(vec3(.42),vec3(1.25),footprint*vec3(1.,2.5,6.));
    float curl=dot(lobes*band,vec3(.36,.21,.115));
    float ceiling=seaMode ? .55+1.13*(cloud-.5)+1.24*curl : .50+.91*(cloud-.5)+curl;
    ceiling=clamp(ceiling,.12,.94);
    if(seaMode && abs(h-ceiling)<.35 && footprint<.22) {
        vec3 small=textureLod(sampler3D(volume,linearRepeat),q.zxy*1.75+.21,0.).gba-.48;
        float skin=(1.-smoothstep(.15,.35,abs(h-ceiling)))*(1.-smoothstep(.06,.22,footprint));
        ceiling+=skin*dot(small,vec3(.18,.091,.044));
    }
    float depth=ceiling-h;
    float density=smoothstep(-.04,.16,amount+curl)*smoothstep(0.,.15,h)*
                  (1.-smoothstep(.87,1.,h))*smoothstep(-.08,.18,depth);
    if(seaMode)density*=clamp(.88+1.65*curl,.42,1.22);
    sunDepth=max(0.,depth+.08)*density;
    return density*min(1.,cover*5.);
}

float fogAbsorption() {
    float strength=scene.fogLayer.w*(1.-max(0.,scene.orbit.w));
    float sigma=scene.fogOrigin.w>1.5 ? 6.8/scene.fogLayer.y : .005;
    return strength*sigma*(1.+scene.weather.x*.26+scene.weather.y*.34);
}

MediumLight fogLight(vec3 d) {
    return mediumLight(d,scene.fogLayer.x+.55*scene.fogLayer.y,diffuseDome());
}
vec3 fogColor(MediumLight light,float shade) {
    // Repeated scattering in a deep bank returns part of the incident
    // flux as diffuse light, losing the forward peak of the first event.
    float column=scene.fogLayer.y*fogAbsorption();
    float albedo=column/(column+2.);
    float diffuse=albedo*(.26+.39*sqrt(max(0.,mediumDirection().y)));
    float broad=sqrt(shade);
    if(scene.fogOrigin.w>1.5) {
        // A sunlit ridge sees a large sky solid angle. In the troughs,
        // the largely isotropic component is fed by skylight instead.
        vec2 lobes=vec2(.29*shade,.26*broad);
        float bounced=diffuse*(.23+.44*broad);
        return light.sky*(.53+.52*broad)+light.beam*(dot(lobes,light.phase)+bounced);
    }
    vec2 lobes=vec2(.20*shade,.23*broad);
    return light.sky*(.79+.28*shade)+light.beam*(dot(lobes,light.phase)+diffuse*(1.-.55*shade));
}
