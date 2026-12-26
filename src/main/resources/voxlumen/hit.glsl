layout(set=0,binding=0) uniform accelerationStructureEXT world;
layout(set=0,binding=2) uniform texture2D images[64];
layout(set=0,binding=3) uniform sampler pixelSampler;

const uint CUTOUT=1u, GLASS=2u, WATER=4u, METAL=8u, DYNAMIC=16u, HAND=32u;
const uint GRASS_PAIR=0xc0u;
const float BIAS=.0012;
struct Vertex { float x,y,z,u,v; uint color,material; };
layout(buffer_reference,std430,buffer_reference_align=4) readonly buffer Vertices { Vertex v[]; };
struct Surface { vec3 normal; vec3 base; uint flags; float alpha; float distance; };
uint seed;
float random01() {
    seed=seed*747796405u+2891336453u;
    uint x=((seed>>((seed>>28u)+4u))^seed)*277803737u;
    return float((x>>22u)^x)*(1.0/4294967296.0);
}
vec3 sphere() {
    float phi=2*PI*random01(), z=2*random01()-1;
    return vec3(vec2(cos(phi),sin(phi))*sqrt(max(0,1-z*z)),z);
}
vec3 cosineSample(vec3 n) {
    vec3 d=n+sphere();
    return dot(d,d)<.00001 ? n : normalize(d);
}
vec3 positionOf(Vertex a) { return vec3(a.x,a.y,a.z); }
vec4 texel(uint material,vec2 uv,float lod) {
    uint slot=(material>>16)&255u;
    if (slot>=64u) return vec4(1);
    return textureLod(sampler2D(images[nonuniformEXT(slot)],pixelSampler),uv,lod);
}
// Both data fetch and hardware triangle tests use the very same index order, including the second geometry.
void triangle(uint id,uint group,uint primitive,out Vertex a,out Vertex b,out Vertex c) {
    uvec4 entry=scene.objects[id];
    Vertices verts=Vertices(entry.xy);
    uint base=((primitive>>1)+(group>0u ? entry.z:0u))*4u;
    bool odd=(primitive&1u)!=0u;
    a=verts.v[base+(odd?2u:0u)];
    b=verts.v[base+(odd?3u:1u)];
    c=verts.v[base+(odd?0u:2u)];
}
vec2 interpUv(Vertex a,Vertex b,Vertex c,vec2 bc) {
    return vec2(a.u,a.v)*(1-bc.x-bc.y)+vec2(b.u,b.v)*bc.x+vec2(c.u,c.v)*bc.y;
}
bool pairedGrass(uint material) { return (material&GRASS_PAIR)==GRASS_PAIR; }
vec4 grassLayer(uint id,uint prim,uint material,vec2 bary,float lod) {
    // Look up the non-indexed attributes by the absolute quad index in the same section.
    // CPU matching has already aligned the corners, including rotated and mirrored faces.
    Vertices vertices=Vertices(scene.objects[id].xy);
    uint base=(material>>8)*4u;
    bool odd=(prim&1u)!=0u;
    Vertex x=vertices.v[base+(odd?2u:0u)];
    Vertex y=vertices.v[base+(odd?3u:1u)];
    Vertex z=vertices.v[base+(odd?0u:2u)];
    vec4 tint=unpackUnorm4x8(x.color)*(1-bary.x-bary.y)+unpackUnorm4x8(y.color)*bary.x+unpackUnorm4x8(z.color)*bary.y;
    return texel(0u,interpUv(x,y,z,bary),lod)*tint;
}
bool acceptHit(uint id,uint group,uint prim,vec2 bary,bool shadow) {
    Vertex a,b,c;
    triangle(id,group,prim,a,b,c);
    if ((a.material&GLASS)!=0u) return !shadow;
    if ((a.material&CUTOUT)==0u) return true;
    bool grass=pairedGrass(a.material);
    float alpha=texel(grass?0u:a.material,interpUv(a,b,c,bary),0).a*unpackUnorm4x8(a.color).a;
    if (grass && alpha<.28) alpha=max(alpha,grassLayer(id,prim,a.material,bary,0).a);
    return alpha>=.28;
}

bool occluded(vec3 p,vec3 d,float limit) {
    if (limit<2*BIAS) return false;
    rayQueryEXT q;
    rayQueryInitializeEXT(q,world,gl_RayFlagsTerminateOnFirstHitEXT,1u,p,BIAS,d,limit);
    while (rayQueryProceedEXT(q)) {
        if (rayQueryGetIntersectionTypeEXT(q,false)==gl_RayQueryCandidateIntersectionTriangleEXT &&
            acceptHit(rayQueryGetIntersectionInstanceCustomIndexEXT(q,false),
                      rayQueryGetIntersectionGeometryIndexEXT(q,false),
                      rayQueryGetIntersectionPrimitiveIndexEXT(q,false),
                      rayQueryGetIntersectionBarycentricsEXT(q,false),true))
            rayQueryConfirmIntersectionEXT(q);
    }
    return rayQueryGetIntersectionTypeEXT(q,true)!=gl_RayQueryCommittedIntersectionNoneEXT;
}

bool traceSurface(vec3 p,vec3 d,uint mask,float maxT,out Surface hit) {
    rayQueryEXT q;
    rayQueryInitializeEXT(q,world,gl_RayFlagsNoneEXT,mask,p,BIAS,d,maxT);
    while (rayQueryProceedEXT(q)) {
        if (rayQueryGetIntersectionTypeEXT(q,false)==gl_RayQueryCandidateIntersectionTriangleEXT &&
            acceptHit(rayQueryGetIntersectionInstanceCustomIndexEXT(q,false),
                      rayQueryGetIntersectionGeometryIndexEXT(q,false),
                      rayQueryGetIntersectionPrimitiveIndexEXT(q,false),
                      rayQueryGetIntersectionBarycentricsEXT(q,false),false))
            rayQueryConfirmIntersectionEXT(q);
    }
    if (rayQueryGetIntersectionTypeEXT(q,true)==gl_RayQueryCommittedIntersectionNoneEXT) return false;
    Vertex a,b,c;
    uint id=rayQueryGetIntersectionInstanceCustomIndexEXT(q,true);
    uint prim=rayQueryGetIntersectionPrimitiveIndexEXT(q,true);
    triangle(id,rayQueryGetIntersectionGeometryIndexEXT(q,true),prim,a,b,c);
    vec2 bc=rayQueryGetIntersectionBarycentricsEXT(q,true);
    vec3 weights=vec3(1-bc.x-bc.y,bc);
    vec3 n=normalize(cross(positionOf(b)-positionOf(a),positionOf(c)-positionOf(a)));
    hit.normal=dot(n,d)<0?n:-n;
    hit.distance=rayQueryGetIntersectionTEXT(q,true);
    bool grass=pairedGrass(a.material);
    hit.flags=grass ? a.material&0x3fu : a.material;
    float footprint=32.0*scene.upY.w*hit.distance/float(scene.dims.y);
    float lod=(hit.flags&DYNAMIC)!=0u ? 0.0 : clamp(log2(max(.6,footprint)),0.0,4.0);
    vec4 tint=unpackUnorm4x8(a.color)*weights.x+unpackUnorm4x8(b.color)*weights.y+unpackUnorm4x8(c.color)*weights.z;
    vec4 albedo=texel(hit.flags,interpUv(a,b,c,bc),lod)*tint;
    if(grass) {
        vec4 layer=grassLayer(id,prim,a.material,bc,lod);
        albedo.rgb=mix(albedo.rgb,layer.rgb,layer.a);
        albedo.a+=layer.a*(1-albedo.a);
    }
    hit.base=albedo.rgb*albedo.rgb;
    hit.alpha=albedo.a;
    return true;
}
