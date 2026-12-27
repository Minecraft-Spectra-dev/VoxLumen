// Included inside main with input pixel p, Sample s and packed guide.
// Compute sky, dir, reversed and motionPx before composing light. This preserves
// the SR shader's rounding and the exact projection used by RR and native FG.
    bool sky=(s.packed&SKY_BIT)!=0u;
    vec3 dir=rayDirection(p);
    vec3 point=dir*s.depth;
    float z=max(.05,dot(point,scene.forwardFar.xyz));
    float reversed=(s.packed&HAND_BIT)!=0u ? 1.0 : (sky ? 0.0 : .05/z);
    point.y-=verticalSpeed(guide.w)*scene.waterDt;
    if (!sky) point+=scene.eyeDeltaValid.xyz;
    float oldZ=dot(point,scene.oldForward.xyz);
    vec2 motionPx=vec2(0);
    if (oldZ>.001 && scene.eyeDeltaValid.w>0 && (s.packed&HAND_BIT)==0u) {
        vec2 ndc=vec2(dot(point,scene.oldRightX.xyz)/scene.oldRightX.w,
                      dot(point,scene.oldUpY.xyz)/scene.oldUpY.w)/oldZ;
        // Motion is previous minus current in input pixels. Both are unjittered.
        motionPx=(ndc*.5+.5)*vec2(scene.dims.xy)-(vec2(p)+.5+scene.jitter.xy);
        motionPx=clamp(motionPx,-vec2(scene.dims.xy),vec2(scene.dims.xy));
    }
