// Convert ray lengths to optical-axis depth. A flat wall parallel to the
// sensor should be in focus all the way to the corners. -1 marks the hand.
float lensDepth(ivec2 p) {
    uint index=addressOf(p);
    uvec4 hit=meterSource.data[index];
    uint flags=geometryOf(hit.w);
    float distanceToHit=uintBitsToFloat(hit.z);
    uint guide=guides.data[index].w;
    if((guide&0xffc00000u)==FIRE_GUIDE) {
        distanceToHit=unpackHalf2x16(guide).x;
        if(distanceToHit==0.) return -1.;
    } else {
        if((flags&HAND_BIT)!=0u) return -1.;
        if((flags&SKY_BIT)!=0u) return 0.;
    }
    vec2 slope=((vec2(p)+.5+scene.jitter.xy)*2./vec2(scene.dims.xy)-1.)*vec2(scene.rightX.w,scene.upY.w);
    return min(4.,sqrt(1.+dot(slope,slope))/max(distanceToHit,.05));
}
