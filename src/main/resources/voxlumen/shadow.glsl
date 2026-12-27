vec3 diskOffset(vec3 dir,int k,int taps,float radius) {
    vec3 a=normalize(cross(dir,abs(dir.y)<.9?vec3(0,1,0):vec3(1,0,0)));
    float phi=float(k)*2.39996323;
    return (a*cos(phi)+cross(dir,a)*sin(phi))*radius*sqrt((float(k)+.5)/float(taps));
}

// Shared by ordinary surfaces and the sunlight samples above the water.
// Trace the outer ring first and fill the disk only on mixed visibility.
float sunDiskVisibilityMask(vec3 p,vec3 l,bool indirect,uint mask) {
    uint blur=shadowBudget();
    float radius=scene.shadow.x;
    int taps=int[](1,3,5,9)[blur];
    float limit=min(130,scene.forwardFar.w);
    float visibility=0;
    if(blur==0u) {
        visibility=occludedMask(p,l,limit,mask)?0:1;
    } else if (indirect && ((scene.mode.z&255u)!=0u || (scene.mode.z&RR_MODE_BIT)!=0u)) {
        // An indirect path already averages over pixels and frames in resolve.
        vec3 d=normalize(l+diskOffset(l,int(random01()*16),16,radius));
        visibility=occludedMask(p,d,limit,mask)?0:1;
    } else {
        // Probe the outer ring first so the early exit keeps the full penumbra.
        // Fill in the inner disk only where some probes were occluded.
        for(int k=0;k<taps;k++) {
            int j=k<3?taps-3+k:k-3;
            vec3 d=normalize(l+diskOffset(l,j,taps,radius));
            if(!occludedMask(p,d,limit,mask)) visibility+=1;
            if(k==2 && (visibility==0 || visibility==3)) {taps=3;break;}
        }
        visibility/=float(taps);
    }
    return visibility;
}
float sunDiskVisibility(vec3 p,vec3 l,bool indirect) {
    return sunDiskVisibilityMask(p,l,indirect,SCENE_MASK);
}
