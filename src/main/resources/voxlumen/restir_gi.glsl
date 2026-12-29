// Spatial ReSTIR GI. All 64 lanes, including misses and partial tiles,
// arrive at a single barrier. A reservoir never outlives the current frame.
struct GICell { vec4 source; vec4 endpoint; vec4 radiance; uvec4 info; };
shared GICell giCell[64];
struct GIReservoir {
    vec3 point;
    vec3 face;
    vec3 radiance;
    float sum;
    float selected;
    float count;
    uint originLane;
};

vec3 giEndpoint,giFace;
bool giStatic(Surface hit) {
    return (hit.flags&(GLASS|WATER|METAL|DYNAMIC|CUTOUT|PARTICLE|ICE))==0u &&
            hit.lab.r<0. && (!hit.animated || (hit.flags&LAVA)!=0u);
}
uint giHash(uint x) {
    x=x*747796405u+2891336453u;
    x=((x>>((x>>28u)+4u))^x)*277803737u;
    return (x>>22u)^x;
}
float giRand(uint x) { return float(giHash(x)>>8u)*(1./16777216.); }

void giOffer(inout GIReservoir r,vec3 p,vec3 face,vec3 L,float weight,uint lane,float draw) {
    float target=luma(L);
    float w=target*weight;
    if(!(w>0.) || isinf(w)) return;
    r.sum+=w;
    if(draw*r.sum<w) {
        r.point=p;
        r.face=face;
        r.radiance=L;
        r.selected=target;
        r.originLane=lane;
    }
}

void storeGI(GIReservoir r,vec3 p,vec3 n,float access,uint index,uint rng) {
    float W=r.selected>0.?r.sum/(r.count*r.selected):0.;
    giCell[gl_LocalInvocationIndex]=GICell(vec4(p,access),vec4(r.point,W),vec4(r.radiance,r.count),
        uvec4(encodeNormal(n),encodeNormal(r.face),index,rng));
}

bool giVisible(vec3 p,vec3 d,float distance) {
    rayQueryEXT q;
    uint mask=lodSegmentMask(SCENE_MASK,p,d,distance);
    rayQueryInitializeEXT(q,world,gl_RayFlagsTerminateOnFirstHitEXT,mask,p,BIAS,d,distance-BIAS);
    while(rayQueryProceedEXT(q)) {
        uint id=rayQueryGetIntersectionInstanceCustomIndexEXT(q,false);
        // Match the diffuse trace: reject projected patches over visible air
        // before interpreting ordinary block materials.
        if((mask&LOD_MASK)!=0u && (scene.objects[id].z&0x80000000u)!=0u) {
            float t=rayQueryGetIntersectionTEXT(q,false);
            if(!lodVisibleAir(p+d*t,true))rayQueryConfirmIntersectionEXT(q);
            continue;
        }
        uint group=rayQueryGetIntersectionGeometryIndexEXT(q,false);
        uint prim=rayQueryGetIntersectionPrimitiveIndexEXT(q,false);
        uint material=candidateMaterial(id,group,prim);
        if((material&GLASS)!=0u || acceptShadow(material,id,group,prim,rayQueryGetIntersectionBarycentricsEXT(q,false),d))
            rayQueryConfirmIntersectionEXT(q);
    }
    return rayQueryGetIntersectionTypeEXT(q,true)==gl_RayQueryCommittedIntersectionNoneEXT;
}

void resampleGI() {
    uint lane=gl_LocalInvocationIndex;
    GICell self=giCell[lane];
    if(self.info.x==0u)return;
    vec3 n=normalOf(self.info.x),p=self.source.xyz;
    uint index=self.info.z, rng=self.info.w;
    float sum=luma(self.radiance.xyz)*self.endpoint.w*self.radiance.w;
    GIReservoir r=GIReservoir(self.endpoint.xyz,normalOf(self.info.y),self.radiance.xyz,sum,
        luma(self.radiance.xyz),self.radiance.w,lane);
    // An odd stride visits distinct cells. One fresh proposal set per pixel.
    uint stride=((rng>>3)&62u)|1u;
    uint eligible=0u;
    for(uint k=1u;k<=7u;k++) {
        uint tap=(lane+k*stride)&63u;
        GICell other=giCell[tap];
        if(other.info.x!=self.info.x || abs(other.source.w-self.source.w)>.02)continue;
        vec3 delta=other.source.xyz-p;
        if(dot(delta,delta)>.09 || abs(dot(delta,n))>.001)continue;
        eligible|=1u<<k;
        if(other.endpoint.w<=0.)continue;
        vec3 source=other.endpoint.xyz-other.source.xyz;
        vec3 to=other.endpoint.xyz-p;
        float d2=dot(to,to),s2=dot(source,source);
        vec3 face=normalOf(other.info.y);
        if(min(s2,d2)<.0001 || dot(n,to)<=0. || dot(face,to)>=0. ||
                dot(n,source)<=1e-8 || dot(face,source)>=-1e-8)continue;
        // Solid-angle Jacobian and cosine-weighted proposal ratio.
        float J=dot(face,to)*s2*sqrt(s2)/(dot(face,source)*d2*sqrt(d2));
        float ratio=dot(n,to)*sqrt(s2)/(dot(n,source)*sqrt(d2));
        if(J<.1 || J>10.)continue;
        giOffer(r,other.endpoint.xyz,face,other.radiance.xyz,
                other.radiance.w*other.endpoint.w*J*ratio,tap,giRand(rng+k+4u));
    }
    if(r.selected<=0.)return;
    vec3 d=r.point-p;
    if(r.originLane!=lane && !giVisible(p,normalize(d),length(d)))return;
    // Count proposals with support at the winner, including zero-valued
    // draws. A coplanar receiver behind a thin wall cannot propose the hit.
    while(eligible!=0u) {
        uint k=uint(findLSB(eligible));
        eligible&=eligible-1u;
        uint tap=(lane+k*stride)&63u;
        vec3 v=r.point-giCell[tap].source.xyz;
        float dist=length(v);
        if(tap==r.originLane || (dist>.01 && dot(v,r.face)<0. && giVisible(giCell[tap].source.xyz,v/dist,dist)))
            r.count+=giCell[tap].radiance.w;
    }
    float scale=r.sum/(r.count*r.selected);
    uvec4 raw=noisy.data[index];
    vec3 light=vec3(unpackHalf2x16(raw.x),unpackHalf2x16(raw.y).x);
    light=clamp(light+r.radiance*scale,vec3(0.),vec3(16.));
    raw.x=packHalf2x16(light.rg);
    raw.y=(raw.y&0xffff0000u)|packHalf2x16(vec2(light.b,0.));
    noisy.data[index]=raw;
}
