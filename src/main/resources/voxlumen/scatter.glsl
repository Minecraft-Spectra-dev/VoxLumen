// Visibility at a point in the medium. Keep the same cutout, particle and
// emitter-owner rules as a surface ray. Transparent panes can filter a beam
// before it reaches the viewer, including when the pane itself is off screen.
vec3 beamFilter(vec3 p,vec3 dir,float limit,uint owner,uint mask) {
    if(limit<=2.*BIAS)return vec3(1);
    rayQueryEXT q;
    uint flags=gl_RayFlagsTerminateOnFirstHitEXT;
    if(owner!=NO_OWNER)flags|=gl_RayFlagsNoOpaqueEXT;
    rayQueryInitializeEXT(q,world,flags,mask,p,BIAS,dir,limit);
    vec3 tint=vec3(1);
    while(rayQueryProceedEXT(q)) {
        if(rayQueryGetIntersectionTypeEXT(q,false)!=gl_RayQueryCandidateIntersectionTriangleEXT)continue;
        uint id=rayQueryGetIntersectionInstanceCustomIndexEXT(q,false);
        uint group=rayQueryGetIntersectionGeometryIndexEXT(q,false);
        uint prim=rayQueryGetIntersectionPrimitiveIndexEXT(q,false);
        uint material=candidateMaterial(id,group,prim);
        if(owner!=NO_OWNER && ownerOf(id,material)==owner)continue;
        if((material&GLASS)!=0u) {
            if((material&(DYNAMIC|ICE|WATER|SEALED))==0u) {
                uint dye=material>>24;
                if(dye>=1u && dye<=17u)tint*=glassDye[dye-1u];
            }
            continue;
        }
        if(acceptMaterial(material,id,group,prim,rayQueryGetIntersectionBarycentricsEXT(q,false),true,false,vec3(0)))
            rayQueryConfirmIntersectionEXT(q);
    }
    return rayQueryGetIntersectionTypeEXT(q,true)==gl_RayQueryCommittedIntersectionNoneEXT?tint:vec3(0);
}

// Henyey-Greenstein relative to isotropic scattering, with a broad component
// for side illumination. The stored surface irradiance already includes 1/pi.
float scatterPhase(float mu,float g) {
    float x=max(.01,1.+g*g-2.*g*clamp(mu,-1.,1.));
    return .25*mix(1.,(1.-g*g)*inversesqrt(x)/x,.72);
}
// Match night visibility across media, while keeping the moon much dimmer
// than the sun. This gain never changes illumination on opaque surfaces.
vec3 beamEnergy() {
    return sunEnergy()*scene.volumeLight.x*(scene.sun.y<0.?2.6:1.);
}

// Cull against the full visible segment once. Retain the strongest contributors
// near that segment, so the shadow-ray cost stays bounded in a room full of lamps.
struct Sources { ivec4 ids; int count; };
Sources sourcesAlong(vec3 origin,vec3 d,float len) {
    Sources s=Sources(ivec4(-1),0);
    if(scene.volumeLight.y<=0.)return s;
    int budget=scene.volumeGrid.z<=12u?2:4;
    vec4 scores=vec4(0);
    for(int id=0;id<int(scene.lightCount);id++) {
        vec4 source=scene.lights[id].centerPower;
        vec3 r=source.xyz-origin;
        r-=d*clamp(dot(r,d),0.,len);
        float r2=dot(r,r);
        float score=source.w*(1.-r2/225.)/(.65+r2);
        if(score<=.001)continue;
        int slot=s.count;
        if(slot==budget) {
            slot=scores.x<scores.y?0:1;
            if(budget==4) {
                if(scores.z<scores[slot])slot=2;
                if(scores.w<scores[slot])slot=3;
            }
            if(score<=scores[slot])continue;
        } else s.count++;
        scores[slot]=score;
        s.ids[slot]=id;
    }
    return s;
}

vec3 scatteredLocal(Sources sources,vec3 p,vec3 d,float g,vec3 extinction) {
    vec3 sum=vec3(0);
    for(int i=0;i<sources.count;i++) {
        Emitter light=scene.lights[sources.ids[i]];
        vec3 r=light.centerPower.xyz-p;
        float r2=dot(r,r);
        if(r2>=225.)continue;
        uint exposed=light.tag&63u;
        if(exposed!=0u && visibleFaces(-r,exposed)==0)continue;
        float power=light.centerPower.w*(1.-r2/225.)/(.65+r2);
        if(power<.001)continue;
        float dist=sqrt(max(1e-8,r2));
        vec3 dir=r/dist;
        uint owner=light.tag>>6;
        bool held=owner==NO_OWNER && dot(light.centerPower.xyz,light.centerPower.xyz)<.1;
        // First-person sources are clamped inside the collision radius. Suppress
        // the artificial veil right at the lens without reducing surface light.
        if(held)power*=.15+.85*smoothstep(.25,2.5,dist);
        vec3 visible=beamFilter(p,dir,dist-BIAS,owner,held?WORLD_MASK:SCENE_MASK);
        // The emitter subtends a finite solid angle close to the light. Broaden
        // the forward lobe there, where the direction to the center is unstable.
        float spread=g*dist*inversesqrt(r2+.65);
        sum+=light.color*visible*exp(-extinction*dist)*(power*scatterPhase(dot(d,dir),spread));
    }
    return sum*scene.volumeLight.y;
}
