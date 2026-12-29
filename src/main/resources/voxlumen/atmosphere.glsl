// Altitude and distances in km. Both hemispheres use the clear horizon at
// the edge of the playable world; the orbital shader takes over in space.
float daylight(){return smoothstep(-.155,.29,scene.sun.y);}
float twilight(){
    return smoothstep(-.31,-.045,scene.sun.y)*(1.-smoothstep(.025,.36,scene.sun.y));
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
// Apply only the additional column on this segment. The clear near range
// keeps nearby surfaces unchanged. Never wash out unlit cave walls with sky.
float segmentVisibility(float travel,float lengthToHit,float skyAccess) {
    float end=scene.forwardFar.w;
    float start=.5*end;
    if(scene.sky.w<.5 || travel+lengthToHit<=start || skyAccess<=0.)return 1.;
    float amount=.16*fogDensity()*airDensity()*smoothstep(0.,.65,skyAccess)*(1.-scene.orbit.w);
    // With a second atmosphere column, a short vanilla distance must not
    // squeeze all the haze of a 32-chunk horizon into the first few chunks.
    if((scene.effects&(1u<<15))!=0u)amount*=min(1.,end/512.);
    float before=1.-amount*smoothstep(start,end,travel);
    float after=1.-amount*smoothstep(start,end,travel+lengthToHit);
    return after/max(1e-5,before);
}
