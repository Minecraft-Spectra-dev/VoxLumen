// Keep the exact fluid triangles for silhouettes, depth, selection and shadows.
// Only the emitted radiance flows. All spatial and temporal rates wrap on the
// same 1024-unit period as the eye and clock (64 texels per noise repeat).
vec3 lavaSurface(Surface hit,vec3 p,vec3 ray,float travel) {
    vec2 xz=vec2(scene.weatherOrigin&1023)+scene.weatherOffset+p.xz;
    float y=scene.cloudOrigin.z+p.y;
    float time=scene.weather.z;
    float pixel=2.*scene.upY.w*travel/(float(scene.dims.y)*max(.04,abs(dot(ray,hit.normal))));
    bool fall=abs(hit.normal.y)<.05;
    // Stretch the stream vertically, running down the wall. Sloping tops
    // share the same field as the lake, even across section boundaries.
    vec2 q=fall?vec2(2.*(xz.x+xz.y),y*.5+time*.25):xz;
    vec2 k=q/16.;
    float layer=fall?0.:y;
    vec2 drift=vec2(noiseAt(vec3(mat2(6,5,-4,8)*k,layer+time*.125)),
                    noiseAt(vec3(mat2(9,-4,4,8)*k,31.-time*.125)))-.5;
    vec2 molten=mat2(13,17,-16,12)*k+.78*drift;
    float fold=noiseAt(vec3(molten,7.+layer+time*.125))-.5;
    float broad=1.-smoothstep(.2,1.1,pixel);
    float mid=1.-smoothstep(.045,.29,pixel);
    float fine=1.-smoothstep(.012,.085,pixel);
    float swirl=noiseAt(vec3(mat2(2,-2,2,2)*molten+1.13*drift,19.-time*.1875))-.5;
    float grain=noiseAt(vec3(mat2(6,7,-7,6)*molten+swirl,43.+time*.25))-.5;
    float flake=noiseAt(vec3(mat2(17,-9,9,17)*molten+2.*grain,15.-time*.25))-.5;
    float detail=1.-smoothstep(.005,.034,pixel);
    float field=fold+.42*mid*swirl+.19*fine*grain+.056*detail*flake;
    // A thin incandescent seam between darker cooling plates. Fade the
    // narrowest features first at grazing angles to avoid shimmering.
    float seam=1.-smoothstep(.004,.048,abs(field));
    float heat=1.-smoothstep(.02,.37,abs(field));
    heat=clamp(heat+.26*drift.x+.13*mid*swirl+.14*fine*grain,0.,1.);
    heat=mix(.54,heat,broad);
    float skin=mid*smoothstep(.25,.34,abs(field)+.21*fine*grain+.11*detail*flake);
    float hot=heat*heat;
    vec3 color=mix(vec3(.34,.029,.009),vec3(1.31,.175,.014),hot);
    color+=vec3(.63,.19,.026)*seam*mid;
    color=mix(color,vec3(.115,.016,.012)*(.96+.62*fine*grain+.55*detail*flake),skin*.88);
    // Retain a little of the atlas animation without tiling it over the lake.
    return color*(.95+.13*hit.base.g)*(fall?.81:1.);
}
