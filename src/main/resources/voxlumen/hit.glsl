layout(set=0,binding=0) uniform accelerationStructureEXT world;
layout(set=0,binding=2) uniform texture2D images[64];
layout(set=0,binding=3) uniform sampler pixelSampler;

const uint CUTOUT=1u, GLASS=2u, WATER=4u, METAL=8u, DYNAMIC=16u, HAND=32u;
const uint WORLD_MASK=1u, HAND_MASK=2u, SELF_MASK=16u, SCENE_MASK=WORLD_MASK|SELF_MASK;
const uint GRASS_PAIR=0xc0u;
const uint PARTICLE=1u<<6, WATER_BODY=1u<<7, OVERLAY_MASK=31u<<12;
const uint FULL_GLASS=1u<<18, ICE_GLASS=1u<<19, ICE=1u<<29, SEALED=1u<<30;
const vec3 glassDye[17]=vec3[](
    vec3(.96,.98,1),vec3(1,.51,.11),vec3(.83,.30,.79),vec3(.31,.74,.98),
    vec3(1,.86,.20),vec3(.53,.84,.19),vec3(.99,.58,.72),vec3(.36,.40,.43),
    vec3(.68,.70,.68),vec3(.15,.65,.69),vec3(.61,.29,.84),vec3(.24,.34,.85),
    vec3(.56,.36,.21),vec3(.39,.56,.15),vec3(.85,.18,.15),vec3(.17,.16,.19),vec3(.13,.10,.17));
const float BIAS=.0012;
// Each block light carries a mask of the exposed unit faces emitted by the chunk compiler.
int visibleFaces(vec3 fromLight,uint exposed) {
    int mask=0;
    for(int axis=0;axis<3;axis++) {
        float x=fromLight[axis];
        if(abs(x)>.5+BIAS*.25) mask|=1<<(axis*2+(x>0?1:0));
    }
    return mask & int(exposed);
}
struct Vertex { float x,y,z,u,v; uint color,material; };
layout(buffer_reference,std430,buffer_reference_align=4) readonly buffer Vertices { Vertex v[]; };
struct Surface { vec3 normal; vec3 base; uint flags; float alpha; float distance; uint owner; float waterline; };
const uint NO_OWNER=0x3ffffffu;
uint ownerOf(uint instance,uint flags) {
    if((flags&DYNAMIC)!=0u || (flags&GRASS_PAIR)==GRASS_PAIR || ((flags>>8)&15u)==0u) return NO_OWNER;
    return (instance<<12)|((flags>>12)&4095u);
}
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
    uint slot=(material&DYNAMIC)!=0u ? (material>>17)&127u : 0u;
    if (slot>=64u) return vec4(1);
    return textureLod(sampler2D(images[nonuniformEXT(slot)],pixelSampler),uv,lod);
}
// Accel.Inputs builds triangle-only BLASes. Every candidate is a triangle,
// and both the material probe and full fetch use the same indexed quad.
uint quadBase(uvec4 entry,uint group,uint primitive) {
    return ((primitive>>1)+(group>0u ? entry.z:0u))*4u;
}
void triangle(Vertices verts,uint base,bool odd,out Vertex a,out Vertex b,out Vertex c) {
    a=verts.v[base+(odd?2u:0u)];
    b=verts.v[base+(odd?3u:1u)];
    c=verts.v[base+(odd?0u:2u)];
}
void triangle(uint id,uint group,uint primitive,out Vertex a,out Vertex b,out Vertex c) {
    uvec4 entry=scene.objects[id];
    triangle(Vertices(entry.xy),quadBase(entry,group,primitive),(primitive&1u)!=0u,a,b,c);
}
vec2 interpUv(Vertex a,Vertex b,Vertex c,vec2 bc) {
    return vec2(a.u,a.v)*(1-bc.x-bc.y)+vec2(b.u,b.v)*bc.x+vec2(c.u,c.v)*bc.y;
}
bool pairedGrass(uint material) { return (material&(DYNAMIC|GRASS_PAIR))==GRASS_PAIR; }
// Match OverlayTexture's RGBA8 texels. Alpha is the fraction of the texture to keep.
vec4 entityOverlay(uint material) {
    uint code=(material&OVERLAY_MASK)>>12;
    if(code==16u) return vec4(1,0,0,178./255.);
    return vec4(1,1,1,1.-ceil(float(code)*12.75)/255.);
}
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
// Surface rays and volume shadows can reject most candidates from one material
// word. Defer vertex attributes until a cutout actually needs an alpha test.
uint candidateMaterial(uint id,uint group,uint prim) {
    uvec4 entry=scene.objects[id];
    uint base=quadBase(entry,group,prim);
    return Vertices(entry.xy).v[base+((prim&1u)!=0u?2u:0u)].material;
}
bool acceptMaterial(uint material,uint id,uint group,uint prim,vec2 bary,bool shadow,bool primary,vec3 point) {
    if(!primary && (material&(DYNAMIC|PARTICLE))==(DYNAMIC|PARTICLE)) return false;
#ifdef STATIC_ONLY
    if((material&DYNAMIC)!=0u) return false;
#endif
    if((material&(GLASS|SEALED))==(GLASS|SEALED))return false;
#ifdef CLIP_BOAT_INTERIORS
    if(!shadow && (material&WATER)!=0u && dryHull(point))return false;
#endif
    if ((material&GLASS)!=0u) return !shadow;
    if ((material&CUTOUT)==0u) return true;
    Vertex a,b,c;
    triangle(id,group,prim,a,b,c);
    bool grass=pairedGrass(a.material);
    float alpha=texel(grass?0u:a.material,interpUv(a,b,c,bary),0).a*unpackUnorm4x8(a.color).a;
    if (grass && alpha<.28) alpha=max(alpha,grassLayer(id,prim,a.material,bary,0).a);
    return alpha>=.28;
}
bool acceptHit(uint id,uint group,uint prim,vec2 bary,bool shadow,bool primary,vec3 point) {
    return acceptMaterial(candidateMaterial(id,group,prim),id,group,prim,bary,shadow,primary,point);
}

bool occludedExcept(vec3 p,vec3 d,float limit,uint owner,uint mask) {
    if (limit<2*BIAS) return false;
    rayQueryEXT q;
    uint flags=gl_RayFlagsTerminateOnFirstHitEXT;
    if(owner!=NO_OWNER) flags|=gl_RayFlagsNoOpaqueEXT;
    rayQueryInitializeEXT(q,world,flags,mask,p,BIAS,d,limit);
    while (rayQueryProceedEXT(q)) {
        uint id=rayQueryGetIntersectionInstanceCustomIndexEXT(q,false);
        uint group=rayQueryGetIntersectionGeometryIndexEXT(q,false);
        uint prim=rayQueryGetIntersectionPrimitiveIndexEXT(q,false);
        uint material=candidateMaterial(id,group,prim);
        if((owner>>12)==id && owner!=NO_OWNER && ownerOf(id,material)==owner)continue;
        if(acceptMaterial(material,id,group,prim,rayQueryGetIntersectionBarycentricsEXT(q,false),true,false,vec3(0)))
            rayQueryConfirmIntersectionEXT(q);
    }
    return rayQueryGetIntersectionTypeEXT(q,true)!=gl_RayQueryCommittedIntersectionNoneEXT;
}
bool occludedExcept(vec3 p,vec3 d,float limit,uint owner) { return occludedExcept(p,d,limit,owner,SCENE_MASK); }
bool occludedMask(vec3 p,vec3 d,float limit,uint mask) { return occludedExcept(p,d,limit,NO_OWNER,mask); }
bool occluded(vec3 p,vec3 d,float limit,uint mask) { return occludedExcept(p,d,limit,NO_OWNER,mask); }
bool occluded(vec3 p,vec3 d,float limit) { return occludedExcept(p,d,limit,NO_OWNER,SCENE_MASK); }

float solidDistance(vec3 p,vec3 d,float limit,uint mask) {
    if (limit<2*BIAS) return limit;
    rayQueryEXT q;
    rayQueryInitializeEXT(q,world,gl_RayFlagsNoneEXT,mask,p,BIAS,d,limit);
    while (rayQueryProceedEXT(q)) {
        if (acceptHit(rayQueryGetIntersectionInstanceCustomIndexEXT(q,false),
                      rayQueryGetIntersectionGeometryIndexEXT(q,false),
                      rayQueryGetIntersectionPrimitiveIndexEXT(q,false),
                      rayQueryGetIntersectionBarycentricsEXT(q,false),true,false,vec3(0)))
            rayQueryConfirmIntersectionEXT(q);
    }
    return rayQueryGetIntersectionTypeEXT(q,true)==gl_RayQueryCommittedIntersectionNoneEXT
            ? limit : rayQueryGetIntersectionTEXT(q,true);
}

bool traceSurface(vec3 p,vec3 d,uint mask,float minT,float maxT,bool primary,out Surface hit) {
    rayQueryEXT q;
    rayQueryInitializeEXT(q,world,gl_RayFlagsNoneEXT,mask,p,minT,d,maxT);
    while (rayQueryProceedEXT(q)) {
        if (acceptHit(rayQueryGetIntersectionInstanceCustomIndexEXT(q,false),
                      rayQueryGetIntersectionGeometryIndexEXT(q,false),
                      rayQueryGetIntersectionPrimitiveIndexEXT(q,false),
                      rayQueryGetIntersectionBarycentricsEXT(q,false),false,primary,
                      p+d*rayQueryGetIntersectionTEXT(q,false)))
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
    hit.owner=ownerOf(id,hit.flags);
    hit.waterline=-1.;
    if((hit.flags&ICE)!=0u || (hit.flags&(GLASS|DYNAMIC|FULL_GLASS))==(GLASS|FULL_GLASS)) {
        uint fill=(hit.flags>>12)&63u;
        if(fill>0u) {
            float localY=dot(vec3(a.y,b.y,c.y),weights)-min(a.y,min(b.y,c.y));
            hit.waterline=abs(n.y)>.5?0.:float(fill)/63.-localY;
        }
    }
    float footprint=32.0*scene.upY.w*hit.distance/float(scene.dims.y);
    float lod=(hit.flags&DYNAMIC)!=0u ? 0.0 : clamp(log2(max(.6,footprint)),0.0,4.0);
    vec4 tint=unpackUnorm4x8(a.color)*weights.x+unpackUnorm4x8(b.color)*weights.y+unpackUnorm4x8(c.color)*weights.z;
    // The medium uses biome tint. Wind and contact normals replace the tiled water animation.
    vec4 albedo=(hit.flags&WATER)!=0u?tint:texel(hit.flags,interpUv(a,b,c,bc),lod)*tint;
    if((hit.flags&(GLASS|WATER|ICE))==GLASS) {
        uint dye=hit.flags>>24;
        if(dye>=1u && dye<=16u && (scene.mode.z&(1u<<16))==0u)
            albedo=vec4(glassDye[dye-1u],.67);
        else if(dye==17u) albedo=vec4(glassDye[16],.93);
        else if(dye==0u && albedo.a<.02) albedo=vec4(.97,.99,1,.04);
    }
    if(grass) {
        vec4 layer=grassLayer(id,prim,a.material,bc,lod);
        albedo.rgb=mix(albedo.rgb,layer.rgb,layer.a);
        albedo.a+=layer.a*(1-albedo.a);
    }
    if((hit.flags&DYNAMIC)!=0u && ((a.material|b.material|c.material)&OVERLAY_MASK)!=0u) {
        vec4 overlay=entityOverlay(a.material)*weights.x+entityOverlay(b.material)*weights.y+entityOverlay(c.material)*weights.z;
        albedo.rgb=mix(overlay.rgb,albedo.rgb,overlay.a);
    }
    hit.base=albedo.rgb*albedo.rgb;
    hit.alpha=albedo.a;
    return true;
}
bool traceSurface(vec3 p,vec3 d,uint mask,float maxT,bool primary,out Surface hit) {
    return traceSurface(p,d,mask,BIAS,maxT,primary,hit);
}
bool traceSurface(vec3 p,vec3 d,uint mask,float maxT,out Surface hit) {
    return traceSurface(p,d,mask,BIAS,maxT,false,hit);
}
