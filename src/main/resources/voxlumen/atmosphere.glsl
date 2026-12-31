// Altitude and distances in km. Both hemispheres use the clear horizon at
// the edge of the playable world; the orbital shader takes over in space.
float daylight(){return smoothstep(-.155,.29,scene.sun.y);}
float twilight(){
    return smoothstep(-.31,-.045,scene.sun.y)*(1.-smoothstep(.025,.36,scene.sun.y));
}
// The bright horizon subtends a small solid angle and contributes little
// cosine-weighted irradiance. Do not turn the sunset aureole into a broad
// daylight source for diffuse receivers. Keep overcast and moonlight intact.
float diffuseSkyGain() {
    float h=scene.sun.y;
    float solar=smoothstep(-.30,-.095,h)*scene.sky.w*scene.sun.w;
    float dusk=mix(.165,.12,smoothstep(.0,.105,h));
    return mix(1.,mix(dusk,.72,smoothstep(.08,.72,h)),solar);
}
float hazeStrength(float density) {
    return 2.*density/(1.+density);
}
vec3 skyChroma(vec3 c) {
    float y=luma(c);
    float chroma=y-min(c.r,min(c.g,c.b));
    float gain=skySaturation();
    if(gain*chroma>y) gain=y/max(chroma,1e-8);
    return max(vec3(0.),mix(vec3(y),c,gain));
}
// Clip every path in world Y. The radial limit is independent of the light
// shaft grid and chunk radius, including where the ray misses terrain.
const float FOG_LIMIT=2048.;
// Keep foreground depths in the same cells across the horizon. A single
// log range tied to the far exit plane moves the first cell by several
// blocks between adjacent rays when the eye is inside a bank.
vec2 fogNearRange(float width,float slices) {
    return vec2(min(18.,width*.35),floor(slices*.35+.5));
}
// Outdoor banks lie in front of shadowed leaves and cave entrances.
// Under a roof, restrict them to paths back into daylight.
float fogExposure(float sky) {
    if(scene.environmentGain.w==0.)return 1.;
    float eye=float((scene.effects>>4)&3u);
    return max(smoothstep(0.,4.,eye),smoothstep(0.,.58,sky));
}

vec2 fogSpan(float y,float dy,float distance) {
    float bottom=scene.fogLayer.x-y,top=bottom+scene.fogLayer.y;
    if(abs(dy)<1e-6)return bottom<0. && top>0.?vec2(0.,distance):vec2(0.);
    vec2 t=vec2(bottom,top)/dy;
    return clamp(vec2(min(t.x,t.y),max(t.x,t.y)),0.,distance);
}
