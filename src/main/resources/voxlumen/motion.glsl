// Included inside main with input pixel p, Sample s and packed guide.
// Compute sky, dir, reversed and motionPx before composing light. This preserves
// the SR shader's rounding and the exact projection used by RR and native FG.
    bool sky=(s.packed&SKY_BIT)!=0u;
    bool hand=(s.packed&HAND_BIT)!=0u;
    vec3 dir=rayDirection(p);
    vec3 point=dir*s.depth;
    float rise=0.;
    bool fireMotion=(guide.w&0xffc00000u)==FIRE_GUIDE;
    if(fireMotion) {
        float dist=unpackHalf2x16(guide.w).x;
        sky=false;
        hand=dist==0.;
        point=dir*dist;
        rise=float((guide.w>>16)&63u)*float(scene.mode.z>>23)/(32.*4096.);
    }
    float z=max(.05,dot(point,scene.forwardFar.xyz));
    float reversed=hand ? 1.0 : (sky ? 0.0 : .05/z);
    float dy=verticalSpeed(guide.w)*scene.waterDt+rise;
    vec2 motionPx=vec2(0);
    // Jitter alone must leave exactly zero velocity, including at LOD distances.
    if(scene.eyeDeltaValid.w>0. && !hand && (dy!=0. || !stationaryCamera())) {
        point.y-=dy;
        if(!sky)point+=scene.eyeDeltaValid.xyz;
        #ifdef RR_PREPARE
        if(!fireMotion && (s.packed&SPEC_BIT)!=0u)
            point+=transmissionShift(s,guide.w,dir,nrm,dy,response);
        #endif
        float oldZ=dot(point,scene.oldForward.xyz);
        if(oldZ>.001) {
            vec2 ndc=vec2(dot(point,scene.oldRightX.xyz)/scene.oldRightX.w,
                          dot(point,scene.oldUpY.xyz)/scene.oldUpY.w)/oldZ;
            // Motion is previous minus current in input pixels. Both are unjittered.
            motionPx=(ndc*.5+.5)*vec2(scene.dims.xy)-(vec2(p)+.5+scene.jitter.xy);
            motionPx=clamp(motionPx,-vec2(scene.dims.xy),vec2(scene.dims.xy));
        } else {
            // A point behind the previous eye has no usable history. Zero motion
            // would incorrectly reuse the current pixel during a quick turn.
            motionPx=vec2(scene.dims.xy);
        }
    }
