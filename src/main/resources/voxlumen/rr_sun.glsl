// RR bypasses native resolve. Filter incident sun in a cross, adding the
// diagonals for wide penumbras. Equal transmissions need no plane test.
// Never blur albedo, emission, local light or motion guides.
bool filterRrSun(ivec2 p,Sample s,uint tag,vec3 response,inout vec3 direct) {
    if(!usePcf() || s.age<.5 || (s.packed&(SKY_BIT|SPEC_BIT|HAND_BIT|MOVING_BIT))!=0u ||
       (tag&WET_GUIDE)!=0u || (tag&0xffc00000u)==FIRE_GUIDE)return false;
    vec3 n=normalize(normalOf(geometryOf(s.packed)));
    const ivec2 offsets[8]=ivec2[](ivec2(-1,0),ivec2(1,0),ivec2(0,-1),ivec2(0,1),
                                ivec2(-1,1),ivec2(1,1),ivec2(-1,-1),ivec2(1,-1));
    float wide=wideRrSun();
    float plane=dot(n,rayDirection(p))*s.depth;
    float tolerance=.009+.0016*s.depth;
    vec3 center=rrSunRGB(s.age),change=vec3(0);
    float total=mix(1.67,2.,wide);
    uint receiver=geometryOf(s.packed);
    for(int i=0;i<(wide>0.?8:4);i++) {
        ivec2 q=p+offsets[i];
        if(any(greaterThanEqual(uvec2(q),scene.dims.xy)))continue;
        uvec4 raw=meterSource.data[addressOf(q)];
        if(geometryOf(raw.w)!=receiver)continue;
        float code=unpackHalf2x16(raw.y).y;
        if(code<.5)continue;
        float kernel=i<4?1.:.5*wide;
        if(code==s.age) {total+=kernel;continue;}
        float error=abs(dot(n,rayDirection(q))*uintBitsToFloat(raw.z)-plane);
        float weight=kernel*max(0.,1.-error/tolerance);
        change+=weight*(rrSunRGB(code)-center);
        total+=weight;
    }
    // The original guide remains usable when RR falls back to native resolve.
    float incident=unpackHalf2x16(tag).x;
    direct=max(vec3(0),direct+response*sunEnergy()*(change*(incident*scene.shadow.w/total)));
    return true;
}
