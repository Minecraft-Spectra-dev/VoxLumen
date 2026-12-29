// Opaque terrain in the ray acceleration structure uses the same packed
// material as the full-resolution camera layer. No block atlas lookup here.

uint lodMask(uint mask) { return lodMesh() ? mask|LOD_MASK : mask; }
// A segment with both endpoints inside the empty sphere cannot hit the
// proxy. Keep the regular world and object masks for the entire segment.
uint lodSegmentMask(uint mask,vec3 p,vec3 d,float limit) {
    if(!lodMesh())return mask;
    vec3 q=p+d*limit;
    return max(dot(p,p),dot(q,q))<scene.lodShift.w ? mask : mask|LOD_MASK;
}
// Clip each reflected segment against the camera's loaded region. A ray
// crossing between opposite sides can travel nearly two view radii.
float lodReflectionRange(vec3 p,vec3 d) {
    if(lodMesh())return 8.e7;
    float b=dot(p,d),r=scene.forwardFar.w;
    float discriminant=b*b+r*r-dot(p,p);
    return discriminant<0. ? .01 : max(.01,sqrt(discriminant)-b);
}

// Keep a distant origin on the right side of its supporting plane even
// when the camera-relative coordinates have exhausted millimetre precision.
float surfaceBias(vec3 p) {
    return lodEnabled() ? max(BIAS,max(abs(p.x),max(abs(p.y),abs(p.z)))*1.e-6) : BIAS;
}
// A grazing water ray can travel millions of blocks while its actual
// interface is only a few blocks above the bed. Bias along the normal.
float interfaceOffset(vec3 p,vec3 n,float travel,bool water) {
    float eps=max(1.5e-4,travel*2e-5);
    if(!water || !lodEnabled() || travel<=scene.forwardFar.w)return eps;
    // The near and LOD copies of water use different vertex quantization.
    // Retain the ordinary separation in their overlap to avoid re-entering
    // the same interface, then grow only with normal-axis float precision.
    return min(eps,max(.006,dot(abs(p),abs(n))*2.4e-7));
}

vec3 lodLamp(Surface s) {
    // Block light is propagated illumination. Only an emissive material
    // contributes its own radiance. Zero block light leaves moonlight alone.
    return vec3(1.,.67,.38)*(s.blockLight*s.blockLight);
}

void lodSurface(vec4 texel,vec3 p,vec3 ray,float t,inout Surface hit) {
    uint code=lodData(texel),tag=code&7u;
    vec3 n=lodFace(tag,p);
    bool water=tag==6u;
    hit.face=dot(n,ray)>0. ? -n : n;
    hit.normal=hit.face;
    hit.base=texel.rgb*texel.rgb;
    hit.alpha=1.;
    hit.owner=NO_OWNER;
    hit.distant=true;
    bool sgEmitter=tag==7u && scene.distantMode==SG_MATERIALS;
    uint emission=sgEmitter ? (code>>3)&15u : tag==7u ? 15u : 0u;
    hit.flags=water ? GLASS|WATER : emission<<8;
    hit.skyAccess=sgEmitter ? float(code>>7) : float((code>>3)&7u)/7.;
    hit.shade=water ? 0. : hit.skyAccess;
    hit.blockLight=tag==7u ? 0. : float(code>>6)/3.;
    hit.waterline=-1.;
    hit.animated=false;
    hit.ao=1.;
    hit.relief=0.;
    hit.reliefSun=1.;
    hit.lab=vec4(-1.,0.,0.,0.);
    hit.distance=t;
}

bool lodProject(vec3 p,ivec2 size,out ivec2 coord) {
    float z=dot(p,scene.forwardFar.xyz);
    if(z<=0.)return false;
    vec2 uv=.5+.5*vec2(dot(p,scene.rightX.xyz)/scene.rightX.w,dot(p,scene.upY.xyz)/scene.upY.w)/z+scene.lodShift.xy;
    if(any(lessThan(uv,vec2(0))) || any(greaterThanEqual(uv,vec2(1))))return false;
    coord=ivec2(uv*vec2(size));
    return true;
}

// A coarse patch extrapolated across a silhouette can float in front
// of the actual terrain. Discard just those intersections, then continue
// traversal to the next blocker. Hidden and off-screen casters stay valid.
bool lodVisibleAir(vec3 p,bool patchHit) {
    ivec2 size=lodSize(true),q;
    if(!lodProject(p,size,q))return false;
    float z=lodZ(q,true);
    if(z<=0.)return patchHit;
    float view=dot(p,scene.forwardFar.xyz);
    float epsilon=max(.012,view*1.e-6);
    if(z-view<=epsilon+view*scene.upY.w/float(size.y))return false;
    // At grazing incidence two points on the same face can have very
    // different depths. Compare in the surface normal's direction instead.
    uint tag=lodData(lodTexel(q,true))&7u;
    if(tag>=6u)return tag!=6u;
    vec3 b=distantPoint(q,size,z);
    return abs(dot(p-b,lodFace(tag,b)))>epsilon;
}

// The acceleration mesh chooses the visible plane. Mirror rays can then
// read its finer albedo without sampling the other side of a silhouette.
vec4 lodDetail(vec3 p,vec4 coarse,float footprint) {
    ivec2 size=lodSize(true),q;
    if(!lodProject(p,size,q))return coarse;
    float z=lodZ(q,true);
    if(z<=0. || abs(z-dot(p,scene.forwardFar.xyz))>.12+2.*footprint)return coarse;
    vec4 texel=lodTexel(q,true);
    return (lodData(texel)&7u)==(lodData(coarse)&7u) ? texel : coarse;
}
