vec3 diskOffset(vec3 dir,int k,int taps,float radius) {
    vec3 a=normalize(cross(dir,abs(dir.y)<.9?vec3(0,1,0):vec3(1,0,0)));
    float phi=float(k)*2.39996323;
    return (a*cos(phi)+cross(dir,a)*sin(phi))*radius*sqrt((float(k)+.5)/float(taps));
}

// Shared by ordinary surfaces and the sunlight samples above the water.
// Trace the outer ring first and fill the disk only on mixed visibility.
vec3 sunDiskVisibilityMask(vec3 p,vec3 l,bool indirect,uint mask) {
    uint blur=shadowBudget();
    float radius=scene.shadow.x;
    int taps=int[](1,3,5,9)[blur];
    float limit=min(130,scene.forwardFar.w);
    if(!reachesSky(p,l,limit))return vec3(0);
    if(blur==0u)return beamFilter(p,l,limit,mask);
    if (indirect && ((scene.mode.z&255u)!=0u || (scene.mode.z&RR_MODE_BIT)!=0u)) {
        // An indirect path already averages over pixels and frames in resolve.
        vec3 d=normalize(l+diskOffset(l,int(random01()*16),16,radius));
        return beamFilter(p,d,limit,mask);
    }
    // Test the outer ring first. A boundary between two colors is a
    // penumbra too, even if all three paths are geometrically unblocked.
    vec3 visibility=vec3(0),first=vec3(0);
    bool same=true;
    for(int k=0;k<taps;k++) {
        int j=k<3?taps-3+k:k-3;
        vec3 d=normalize(l+diskOffset(l,j,taps,radius));
        vec3 v=beamFilter(p,d,limit,mask);
        if(k==0)first=v;
        else if(k<3)same=same && all(equal(v,first));
        if(k==2 && same)return first;
        visibility+=v;
    }
    return visibility/float(taps);
}
