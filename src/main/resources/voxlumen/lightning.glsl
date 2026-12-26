// Lightning is transient radiance along the *current ray*, not an opaque
// primitive. It cannot cast a shadow, take over motion vectors or disappear
// at the terrain fog cutoff. Only the nearest actual surface clips the ray.
vec3 discharge(vec3 origin,vec3 d,float limit,float travel) {
    vec3 total=vec3(0);
    vec3 inverseRay=mix(vec3(-1),vec3(1),greaterThanEqual(d,vec3(0)))/max(abs(d),vec3(1e-7));
    float angular=2.*scene.upY.w/float(scene.dims.y);
    for(uint i=0u;i<scene.strikeCount;i++) {
        Strike bolt=scene.strikes[i];
        bool quiet=bolt.foot.w<0.;
        vec3 eye=origin-bolt.foot.xyz;
        vec3 light=vec3(0);
        uint id=bolt.first;
        while(id<bolt.end) {
            vec4 a=uintBitsToFloat(scene.objects[id]);
            vec4 b=uintBitsToFloat(scene.objects[id+1u]);
            if(a.w<0.) {
                // Expand by the finite corona and pixel footprint of this node.
                vec3 extent=max(abs(a.xyz-eye),abs(b.xyz-eye));
                float pad=22.*b.w+max(.023,angular*6.)*(travel+length(extent));
                vec3 nearT=(a.xyz-pad-eye)*inverseRay,farT=(b.xyz+pad-eye)*inverseRay;
                vec3 lo=min(nearT,farT),hi=max(nearT,farT);
                float entry=max(max(lo.x,lo.y),max(0.,lo.z));
                float exitT=min(min(hi.x,hi.y),min(limit,hi.z));
                id+=exitT<entry ? uint(-a.w) : 2u;
                continue;
            }
            id+=2u;
            // Distance in the plane perpendicular to the ray. Clamp to the
            // finite segment before testing the depth of the closest point.
            vec3 base=a.xyz-eye,ab=b.xyz-a.xyz;
            vec3 side=ab-d*dot(ab,d);
            float f=clamp(-dot(base,side)/max(1e-10,dot(side,side)),0.,1.);
            vec3 p=base+ab*f;
            float t=dot(p,d);
            if(t<=.002 || t>limit)continue;
            vec3 offset=p-d*t;
            float dist2=dot(offset,offset);
            float depth=t+travel;
            float pixel=angular*depth;
            float halo=7.*b.w+max(.007*depth,1.85*pixel);
            if(dist2>8.*halo*halo)continue;
            float width=.57*b.w;
            float variance=width*width+.33*pixel*pixel;
            float coverage=width*inversesqrt(variance);
            float core=exp2(-1.48*dist2/variance)*coverage;
            if(quiet) {
                light=max(light,vec3(.17,.21,.28)*a.w*core);
                continue;
            }
            float hot=2.35*b.w+.78*pixel;
            float sheath=exp2(-1.45*dist2/(hot*hot));
            float glow=exp2(-1.25*dist2/(halo*halo));
            float power=a.w*bolt.foot.w*exp2(-depth*.0026);
            // A white-hot leader, colder ionized sheath and a softer scatter
            // lobe. Max prevents every polyline joint from becoming a bead.
            vec3 channel=vec3(25.,29.,31.)*core;
            channel+=vec3(.7,.94,2.7)*sheath*sqrt(coverage);
            channel+=vec3(.115,.156,.49)*glow;
            float top=1.-smoothstep(.81,1.,(p.y+eye.y)/(bolt.crown.y-bolt.foot.y));
            light=max(light,channel*(power*top));
        }
        float impactT=dot(-eye,d);
        if(!quiet && impactT>0. && impactT<limit+.035) {
            vec3 v=eye+impactT*d;
            float radius=.17+impactT*.003;
            float r2=dot(v,v)/(radius*radius);
            light+=bolt.foot.w*vec3(.94,.8,1.35)*(1.54*exp2(-2.8*r2)+.19*exp2(-.12*r2));
        }
        total+=light;
    }
    return total;
}

// Model large-scale scatter separately from the thin channels. Query the same
// advected cloud map for the sky and for highlights in water, metal and glass.
float stormAlign(vec3 d,vec3 p) {return dot(d,p)/max(.001,length(p));}
vec3 lightningSky(vec3 d) {
    vec3 glow=vec3(0);
    for(uint i=0u;i<scene.strikeCount;i++) {
        Strike bolt=scene.strikes[i];
        if(bolt.foot.w<=0.)continue;
        float range=length(bolt.foot.xyz);
        float power=bolt.foot.w*exp2(-range*.0022);
        float h=bolt.crown.y-bolt.foot.y;
        vec3 high=mix(bolt.foot.xyz,bolt.crown,clamp(range*.49/h,.025,.86));
        float scatter=exp2(13.*(stormAlign(d,high)-1.));
        float pulse=exp2(7.*(stormAlign(d,bolt.crown)-1.));
        float low=exp2(62.*(stormAlign(d,bolt.lower)-1.));
        float flash=.014+.103*scatter+.082*pulse+.137*low;
        glow+=vec3(.46,.56,1.)*power*flash;
    }
    return glow;
}

// A compact source at the actual lower kink plus a broader high source. Keep
// flash lighting out of the diffuse history and test real terrain occlusion.
vec3 lightningLight(vec3 p,vec3 n,uint mask) {
    vec3 light=vec3(0);
    for(uint i=0u;i<scene.strikeCount;i++) {
        Strike bolt=scene.strikes[i];
        if(bolt.foot.w<=0.)continue;
        vec3 toBolt=bolt.lower-p;
        float dist=length(toBolt);
        vec3 target=mix(bolt.lower,bolt.crown,min(.56,(27.+.5*dist)/(bolt.crown.y-bolt.foot.y)));
        vec3 toCloud=target-p;
        float height=max(.01,length(toCloud));
        vec3 l=toCloud/height;
        float low=0.,high=max(0.,dot(n,l))*1.6/(1.+.00020*dist*dist);
        if(high>0. && occludedMask(p,l,min(height,scene.forwardFar.w),mask))high=0.;
        if(dist<52. && dist>.01) {
            l=toBolt/dist;
            low=max(0.,dot(n,l))*145./(9.+dist*dist)*(1.-smoothstep(28.,52.,dist));
            if(low>0. && occludedMask(p,l,dist,mask))low=0.;
        }
        light+=bolt.foot.w*(vec3(.46,.63,1.)*high+vec3(.73,.84,1.)*low);
    }
    return light;
}
