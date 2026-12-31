const uint CUTOUT=1u, GLASS=2u, WATER=4u, METAL=8u, DYNAMIC=16u, HAND=32u;
const uint FRONT_ONLY=HAND; // Static cutouts with a matching back face.
const uint WORLD_MASK=1u, HAND_MASK=2u, SELF_MASK=16u, SCENE_MASK=WORLD_MASK|SELF_MASK;
const uint GRASS_PAIR=0xc0u;
const uint PARTICLE=1u<<6, WATER_BODY=1u<<7, OVERLAY_MASK=31u<<12;
const uint SIGN_MASK=29u<<12, SIGN_COLOR=30u<<12;
const uint LABEL_MASK=25u<<12, LABEL_COLOR=26u<<12;
bool nameLabel(uint material) {
    uint tag=material&(DYNAMIC|OVERLAY_MASK);
    return tag==(DYNAMIC|LABEL_MASK) || tag==(DYNAMIC|LABEL_COLOR);
}
const uint BEAM_CORE=27u<<12, BEAM_GLOW=28u<<12;
bool beaconBeam(uint material) {
    uint tag=material&(DYNAMIC|OVERLAY_MASK);
    return tag==(DYNAMIC|BEAM_CORE) || tag==(DYNAMIC|BEAM_GLOW);
}
const uint FULL_GLASS=1u<<18, ICE_GLASS=1u<<19, GLASS_JOIN=1u<<20, ICE=1u<<29, SEALED=1u<<30;
const uint LAVA=1u<<31;
const uint FINISH=ICE, GRATE=FINISH|(28u<<24);
const uint LEAF=FINISH|(8u<<24), HERB=FINISH|(16u<<24);
const uint FIRE_KIND=GLASS|(7u<<24), FLAME=1u<<24, WICK=2u<<24, TORCH=3u<<24,
           CANDLE=4u<<24, LOG=5u<<24, LANTERN=6u<<24, ITEM_TORCH=7u<<24;
const uint SOUL=1u<<27, COPPER=1u<<28;
const uint LICHEN=30u<<24, BERRIES=31u<<24;
// Static berry quads with opaque vertex tint reuse its alpha for corner
// light. Cutout coverage still comes from the atlas, including in shadows.
bool vineLight(uint flags) {
    return (flags&(0xff000000u|DYNAMIC|GLASS|GRASS_PAIR))==(BERRIES|0x80u);
}
const uint PORTAL_KIND=DYNAMIC|PARTICLE|GLASS|FINISH|(31u<<24);
const uint END_PORTAL=DYNAMIC|(1u<<27), NETHER_PORTAL=2u<<27;
#ifdef TRACE_PORTALS
vec3 endPortalSurface(uint starSlot,uint skySlot,vec3 ray);
#endif
const uint SMOKE=DYNAMIC|PARTICLE|(1u<<27), SPARK=DYNAMIC|PARTICLE|(1u<<28);
const uint PARTICLE_KIND=DYNAMIC|PARTICLE|(31u<<24);
// Bounds carry their center and half-size in the unused UV / tint words.
struct Flame { vec3 center; vec3 radius; uint flags; float entry; uint owner; };
#ifdef TRACE_FIRE
vec3 flameColor(float heat,bool soul,bool copper);
vec4 integrateFire(Flame fire,vec3 origin,vec3 ray,float nearT,float farT,bool primary);
#endif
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
float vertexCoverage(Vertex a) {
    return vineLight(a.material)?1.:unpackUnorm4x8(a.color).a;
}
layout(buffer_reference,std430,buffer_reference_align=4) readonly buffer Vertices { Vertex v[]; };
struct Surface {
    vec3 normal; vec3 base; uint flags; float alpha; float distance; uint owner; float waterline;
    vec3 face; float ao; vec4 lab; // geometric normal, material occlusion, smoothness (-1 if absent), F0/ID, B code, emission
    float relief,reliefSun; // extra eye depth, local visibility of the celestial light
    float smoke; vec4 glow; float fireDepth; uint fireGuide;
    float skyAccess,shade; // baked occlusion on solids, animated crest mask on open water
    bool animated;
#ifdef LOD_PATHS
    float blockLight;
    bool distant;
#endif
};
// Geometry.finish packs dry surfaces into the otherwise unused ice/dye field.
// Decode before looking up companions so an explicit _s map always wins.
vec4 integratedSurface(uint code) {
    if(code>=28u)code=22u-5u*(code-28u); // One-sided grates, fresh to oxidized.
    if(code==27u)return vec4(153./255.,5.,0.,0.);
    if(code==26u)return vec4(160./255.,10.,0.,0.);
    if(code==25u)return vec4(254./255.,44.,0.,0.);
    if(code==24u)return vec4(100./255.,240.,0.,0.);
    if(code==23u)return vec4(200./255.,238.,0.,0.);
    return vec4(float(code)*(10./255.),255.,0.,0.);
}
#ifdef LAB_PBR
float leafChannel(vec2 uv);
void labSurface(Vertex a,Vertex b,Vertex c,vec3 ray,bool primary,bool waterSun,float pixelWidth,inout vec2 uv,inout Surface hit);
#endif
const uint NO_OWNER=0x3ffffffu;
#ifdef LOD_PATHS
void lodSurface(vec4 texel,vec3 p,vec3 ray,float t,inout Surface hit);
vec4 lodDetail(vec3 p,vec4 coarse,float footprint);
bool lodVisibleAir(vec3 p,bool patchHit);
#endif
uint ownerOf(uint instance,uint flags) {
    if((flags&DYNAMIC)!=0u || (flags&GRASS_PAIR)==GRASS_PAIR || ((flags>>8)&15u)==0u) return NO_OWNER;
    return (instance<<12)|((flags>>12)&4095u);
}
vec3 positionOf(Vertex a) { return vec3(a.x,a.y,a.z); }
bool pairedGrass(uint material) { return (material&(DYNAMIC|GRASS_PAIR))==GRASS_PAIR; }
uint shadowDye(uint material) {
    if((material&(GLASS|DYNAMIC|ICE|WATER|SEALED))!=GLASS)return 0u;
    uint dye=material>>24;
    return dye<=17u?dye:0u;
}

#ifndef VERTICES_ONLY
layout(set=0,binding=0) uniform accelerationStructureEXT world;
layout(set=0,binding=2) uniform texture2D images[64];
layout(set=0,binding=3) uniform sampler pixelSampler;
// The linear step alone leaves visible screen-space bands when a sampler
// consumes only a few bits. Use the PCG output permutation for both paths.
uint randomBits(inout uint state) {
    state=state*747796405u+2891336453u;
    uint x=((state>>((state>>28u)+4u))^state)*277803737u;
    return (x>>22u)^x;
}
uint sampleHash(uint index) { return randomBits(index); }
uint seed;
float random01() {
    return float(randomBits(seed))*(1.0/4294967296.0);
}
vec3 sphere() {
    float phi=2*PI*random01(), z=2*random01()-1;
    return vec3(vec2(cos(phi),sin(phi))*sqrt(max(0,1-z*z)),z);
}
vec3 cosineSample(vec3 n) {
    vec3 d=n+sphere();
    return dot(d,d)<.00001 ? n : normalize(d);
}
vec4 texel(uint material,vec2 uv,float lod) {
    uint slot=(material&DYNAMIC)!=0u ? (material>>17)&127u : 0u;
    if (slot>=64u) return vec4(1);
    vec4 pixel=textureLod(sampler2D(images[nonuniformEXT(slot)],pixelSampler),uv,lod);
    // Minecraft stores grayscale glyph coverage in R8, colored glyphs in RGBA8.
    uint tag=material&(DYNAMIC|OVERLAY_MASK);
    return tag==(DYNAMIC|SIGN_MASK) || tag==(DYNAMIC|LABEL_MASK) ? vec4(1,1,1,pixel.r) : pixel;
}
bool signInk(uint material) {
    uint tag=material&(DYNAMIC|OVERLAY_MASK);
    return tag==(DYNAMIC|SIGN_MASK) || tag==(DYNAMIC|SIGN_COLOR);
}
// Accel.Inputs builds triangle-only BLASes. Every candidate is a triangle,
// and both the material probe and full fetch use the same indexed quad.
uint quadBase(uvec4 entry,uint group,uint primitive) {
    return ((primitive>>1)+(group>0u ? entry.z&0x7fffffffu:0u))*4u;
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
// Match OverlayTexture's RGBA8 texels. Alpha is the fraction of the texture to keep.
vec4 entityOverlay(uint material) {
    uint code=(material&OVERLAY_MASK)>>12;
    if(code==16u) return vec4(1,0,0,178./255.);
    return vec4(1,1,1,1.-ceil(float(code)*12.75)/255.);
}
// The odd corner carries a second texture slot, never a second surface.
// Decode after the closest hit so shadows and water contact use body coverage.
void entityEyes(uint kind,uint slot,vec2 uv,inout vec3 color,inout uint flags) {
    float mask=1.;
    if(kind==3u) {
        // The allay has no eye layer. Both eyes occupy 1x2 pixels in the 32x32 skin.
        ivec2 p=ivec2(floor(uv*32.));
        if((p.x!=6 && p.x!=8) || p.y<7 || p.y>=9)return;
    } else {
        // The dragon's eye texture also paints the mouth and both jaws.
        if(kind==2u && (uv.x<128./256. || uv.x>=144./256. || uv.y<46./256. || uv.y>=55./256.))return;
        vec4 eye=textureLod(sampler2D(images[nonuniformEXT(slot)],pixelSampler),uv,0.);
        if(eye.a<=0.)return;
        color=mix(color,eye.rgb,eye.a);
        mask=eye.a;
    }
    uint level=max((flags>>8)&15u,uint(round(10.*sqrt(mask))));
    flags=(flags&~(15u<<8))|(level<<8);
}
// The odd corner holds the layer index and count. Resolve patterns only
// for the closest hit, using the cloth alpha for ray and shadow coverage.
vec4 bannerLayers(uint id,uint material,uint reference,vec2 uv,vec4 cloth) {
    Vertices vertices=Vertices(scene.objects[id].xy);
    uint start=reference>>5, count=min(reference&31u,16u);
    for(uint i=0u;i<count;i++) {
        Vertex layer=vertices.v[start+i];
        vec2 mapped=uv*vec2(layer.x,layer.y)+vec2(layer.z,layer.u);
        vec4 pattern=texel(material,mapped,0.)*unpackUnorm4x8(layer.color);
        cloth.rgb=mix(cloth.rgb,pattern.rgb,pattern.a);
    }
    return cloth;
}
float cornerSky(Vertex a,Vertex b,Vertex c,vec3 weights) {
    uvec3 sky=(uvec3(a.material,b.material,c.material)>>12u)&255u;
    return min(1.,dot(weights,vec3(sky))/240.);
}
vec4 grassLayer(uint id,uint prim,uint material,vec3 weights,float lod,out float skyAccess) {
    // Look up the non-indexed attributes by the absolute quad index in the same section.
    // CPU matching has already aligned the corners, including rotated and mirrored faces.
    Vertices vertices=Vertices(scene.objects[id].xy);
    uint base=(material>>8)*4u;
    bool odd=(prim&1u)!=0u;
    Vertex x=vertices.v[base+(odd?2u:0u)];
    Vertex y=vertices.v[base+(odd?3u:1u)];
    Vertex z=vertices.v[base+(odd?0u:2u)];
    // The base's upper bits hold the mask index. Read lighting from the
    // aligned mask vertices instead, without a second attribute lookup.
    skyAccess=cornerSky(x,y,z,weights);
    vec4 tint=unpackUnorm4x8(x.color)*weights.x+unpackUnorm4x8(y.color)*weights.y+unpackUnorm4x8(z.color)*weights.z;
    return texel(0u,interpUv(x,y,z,weights.yz),lod)*tint;
}
// Surface rays and volume shadows can reject most candidates from one material
// word. Defer vertex attributes until a cutout actually needs an alpha test.
uint candidateMaterial(uint id,uint group,uint prim) {
    uvec4 entry=scene.objects[id];
    uint base=quadBase(entry,group,prim);
    return Vertices(entry.xy).v[base+((prim&1u)!=0u?2u:0u)].material;
}
bool acceptMaterial(uint material,uint id,uint group,uint prim,vec2 bary,bool shadow,bool primary,vec3 point,
                    vec3 ray,float t,out float density,out Flame fire) {
    density=0.;
    fire.flags=0u;
#ifdef AIR_PRIMARY_PASS
    // Fire bounds and particle sprites can contribute even when there is
    // no committed surface. The optical pass must see the entire original ray.
    if(!shadow && !pairedGrass(material) &&
            ((material&DYNAMIC)!=0u || (material&(GLASS|SEALED))==SEALED || (material&FIRE_KIND)==WICK)) {
        needsFullTrace=true;
        return false;
    }
#endif
    if((material&(GLASS|SEALED))==SEALED && !pairedGrass(material)) {
#ifdef TRACE_FIRE
        if(!shadow) {
            Vertex a,b,c;
            triangle(id,group,prim,a,b,c);
            vec3 va=positionOf(a),vb=positionOf(b),vc=positionOf(c);
            vec3 local=va*(1.-bary.x-bary.y)+vb*bary.x+vc*bary.y;
            fire.center=vec3(a.u,a.v,uintBitsToFloat(a.color))-local+t*ray;
            fire.radius=vec3(b.u,b.v,uintBitsToFloat(b.color));
            fire.flags=material;
            fire.owner=ownerOf(id,material);
            fire.entry=t;
            if(dot(cross(vb-va,vc-va),ray)>=0.) {
                vec3 ext=abs(fire.radius);
                if((fire.flags&FIRE_KIND)==ITEM_TORCH)ext+=.63*length(ext);
                if(any(greaterThan(abs(fire.center),ext)))fire.flags=0u;
                fire.entry=0.;
            }
        }
#endif
        return false;
    }
    if(!primary && (material&(DYNAMIC|PARTICLE))==(DYNAMIC|PARTICLE)) return false;
    if(shadow && signInk(material)) return false;
    if(!primary && nameLabel(material))return false;
    if(beaconBeam(material))return !shadow;
#ifdef STATIC_ONLY
    if((material&DYNAMIC)!=0u) return false;
#endif
    if((material&(GLASS|SEALED))==(GLASS|SEALED))return false;
    uint portal=material&PORTAL_KIND;
    // Block emitters sit between the portal faces. They must not shadow
    // themselves, and projected End textures have no per-vertex alpha UVs.
    if(portal==END_PORTAL || portal==NETHER_PORTAL)return !shadow;
#ifdef CLIP_BOAT_INTERIORS
    if(!shadow && (material&WATER)!=0u && dryHull(point))return false;
#endif
    if ((material&GLASS)!=0u) return !shadow;
    if ((material&CUTOUT)==0u) return true;
    bool oneSided=(portal&~(3u<<24))==GRATE || (material&(DYNAMIC|FRONT_ONLY))==FRONT_ONLY;
#if (defined(INTEGRATED_RR) || defined(INTEGRATED_NATIVE)) && defined(LOD_DIFFUSE)
    if((material&DYNAMIC)==0u && !pairedGrass(material) && !oneSided) {
        Vertex x,y,z;
        triangle(id,group,prim,x,y,z);
        return texel(0u,interpUv(x,y,z,bary),0).a*vertexCoverage(x)>=.28;
    }
#endif
#ifdef SHORE_RECEIVER
    // Consume the positions for the winding test before
    // loading UVs so both sets need not stay live during the shadow test.
    if(!pairedGrass(material) && oneSided) {
        Vertex x,y,z;
        triangle(id,group,prim,x,y,z);
        if(dot(cross(positionOf(y)-positionOf(x),positionOf(z)-positionOf(x)),ray)>=0.)return false;
    }
#endif
    Vertex a,b,c;
    triangle(id,group,prim,a,b,c);
    bool grass=pairedGrass(a.material);
#ifdef LOD_DIFFUSE
    // A seated player's hands and legs can enclose a paddle or the deck.
    // Let diffuse rays leave those boxes, preserving exterior shadows,
    // occlusion from the entry faces and the player's reflection.
    if(!shadow && (material&(DYNAMIC|WATER_BODY))==(DYNAMIC|WATER_BODY)
            && scene.objects[id].w==0u && dot(cross(positionOf(b)-positionOf(a),positionOf(c)-positionOf(a)),ray)>=0.)
        return false;
#endif
#ifndef SHORE_RECEIVER
    // Testing both sides closes grate holes and overlays mirrored plant UVs.
    if(!grass && oneSided && dot(cross(positionOf(b)-positionOf(a),positionOf(c)-positionOf(a)),ray)>=0.)
        return false;
#endif
    vec2 uv=interpUv(a,b,c,bary);
#ifdef TRACE_FIRE
    uint effect=a.material&PARTICLE_KIND;
    if(!shadow && !grass && (effect==SMOKE || effect==SPARK || (effect&FIRE_KIND)==WICK)) {
        vec2 ua=vec2(a.u,a.v),uc=vec2(c.u,c.v);
        vec2 delta=2.*(uv-min(ua,uc))/max(abs(ua-uc),vec2(1e-7))-1.;
        float r=dot(delta,delta);
        if(effect!=SMOKE) {
            // Tiny free droplets and sparks use a spherical chord profile.
            density=sqrt(max(0.,1.-r*(effect==SPARK?9.:43.)));
            return density>.05;
        }
        uint slot=(a.material>>17)&127u;
        if(slot>=64u)return false;
        float a0=textureLod(sampler2D(images[nonuniformEXT(slot)],linearRepeat),uv,0.).a;
        density=-.37*a0*unpackUnorm4x8(a.color).a*(1.-smoothstep(.08,.94,r));
        return false;
    }
#endif
    float alpha=texel(grass?0u:a.material,uv,0).a*vertexCoverage(a);
    if (grass && alpha<.28) {
        float unused;
        alpha=max(alpha,grassLayer(id,prim,a.material,vec3(1.-bary.x-bary.y,bary),0.,unused).a);
    }
    return alpha>=(nameLabel(material)?.004:.28);
}
bool acceptShadow(uint material,uint id,uint group,uint prim,vec2 bary,vec3 ray) {
    float density;
    Flame fire;
    return acceptMaterial(material,id,group,prim,bary,true,false,vec3(0),ray,0.,density,fire);
}

// Unlike exposed faces, a glass-to-glass join has no change of IOR.
// One quad represents both half layers, independent of ray direction.
bool glassJoin(uint material) {
    return (material&(DYNAMIC|GLASS|GLASS_JOIN))==(GLASS|GLASS_JOIN);
}
vec3 layerTint(uint material,uint dye) {
    vec3 filterColor=glassDye[dye-1u];
    uint other=(material>>12)&31u;
    if(glassJoin(material) && other!=0u)filterColor*=glassDye[other-1u];
    return filterColor;
}
vec3 cameraDye(uint dye) {
    if(dye==0u)return vec3(1);
    return mix(vec3(1),glassDye[dye-1u],.68*(dye==17u?.93:.67));
}
vec3 glassTransmission(vec3 tint) {
    float strength=glassTintStrength();
    if(strength<=0.)return vec3(1);
    return strength==1.?tint:pow(tint,vec3(strength));
}

// Matches Geometry.ownerBit. A point source only needs to override hardware
// opacity if its own triangles may be opaque. Cutouts still reach ownerOf.
// Compute once per light, outside the soft-shadow loop.
uint shadowFlags(uint owner) {
    uint flags=gl_RayFlagsTerminateOnFirstHitEXT;
    if(owner!=NO_OWNER) {
        uint bit=1u<<(((owner&4095u)*0x9e3779b9u)>>27u);
        if((scene.objects[owner>>12].w&bit)!=0u)flags|=gl_RayFlagsNoOpaqueEXT;
    }
    return flags;
}

#ifdef DENSE_OPEN_RR
// A luminous solid can be hit by its own ray. Test the opaque geometry in
// hardware first, but never treat the emitter itself as a blocker. A miss
// proves the identical second ray only needs the programmable geometry.
bool opaqueBlocker(vec3 p,vec3 d,float limit,uint owner,uint mask,inout uint remaining) {
    rayQueryEXT q;
    const uint flags=gl_RayFlagsCullNoOpaqueEXT|gl_RayFlagsTerminateOnFirstHitEXT;
    rayQueryInitializeEXT(q,accelerationStructureEXT(scene.shadows.xy),flags,mask,p,BIAS,d,limit);
    while(rayQueryProceedEXT(q)){}
    if(rayQueryGetIntersectionTypeEXT(q,true)==gl_RayQueryCommittedIntersectionNoneEXT) {
        remaining=gl_RayFlagsTerminateOnFirstHitEXT|gl_RayFlagsCullOpaqueEXT;
        return false;
    }
    // An ambiguous hit must leave NoOpaque in place. The first intersection
    // need not be the nearest, and another solid may still occlude this lamp.
    uint id=rayQueryGetIntersectionInstanceCustomIndexEXT(q,true);
    uint group=rayQueryGetIntersectionGeometryIndexEXT(q,true);
    if(group!=0u || scene.objects[id].z==0u || (scene.objects[id].z&0x80000000u)!=0u)return false;
    uint prim=rayQueryGetIntersectionPrimitiveIndexEXT(q,true);
    uint material=candidateMaterial(id,group,prim);
    if((material&(DYNAMIC|GLASS|CUTOUT|SEALED))!=0u || (material&PORTAL_KIND)==NETHER_PORTAL)return false;
    return ownerOf(id,material)!=owner;
}
#endif

// Unordered shadow queries, shared by surface lights and participating
// media. Glass is not a committed hit: a wall or cutout behind it must still
// be able to block the entire beam. Geometry-only probes skip the tint.
vec3 beamFilter(vec3 p,vec3 d,float limit,uint owner,uint mask,bool color,uint flags,float proxyMin,bool solar) {
    if(limit<2*BIAS)return vec3(1);
#ifdef DENSE_OPEN_RR
    // openDiffuseRr excludes the distant mesh, including its proxy mask.
    if((flags&gl_RayFlagsNoOpaqueEXT)!=0u &&
            opaqueBlocker(p,d,limit,owner,mask,flags))return vec3(0);
#endif
    rayQueryEXT q;
#ifdef DENSE_OPEN_RR
    rayQueryInitializeEXT(q,accelerationStructureEXT(scene.shadows.xy),flags,mask,p,BIAS,d,limit);
#else
    if(any(notEqual(scene.shadows.xy,uvec2(0))))
        rayQueryInitializeEXT(q,accelerationStructureEXT(scene.shadows.xy),flags,mask,p,BIAS,d,limit);
    else rayQueryInitializeEXT(q,world,flags,mask,p,BIAS,d,limit);
#endif
    vec3 tint=vec3(1);
    float foliage=1.;
    vec2 layers=vec2(-1.);
    while (rayQueryProceedEXT(q)) {
        uint id=rayQueryGetIntersectionInstanceCustomIndexEXT(q,false);
        uint group=rayQueryGetIntersectionGeometryIndexEXT(q,false);
        uint prim=rayQueryGetIntersectionPrimitiveIndexEXT(q,false);
        if(!OPEN_SKY_RR && (mask&32u)!=0u && (scene.objects[id].z&0x80000000u)!=0u) {
            // Only projected patches are non-opaque. Leave real ledges and
            // near geometry on the hardware's opaque traversal path.
            float t=rayQueryGetIntersectionTEXT(q,false);
            if(t<proxyMin)continue;
#ifdef LOD_PATHS
            if(lodVisibleAir(p+t*d,true))continue;
#endif
            // All shadow queries use TerminateOnFirstHit. Commit blockers
            // through the query loop instead of leaving a live candidate.
            rayQueryConfirmIntersectionEXT(q);
            continue;
        }
        uint material=candidateMaterial(id,group,prim);
        if((owner>>12)==id && owner!=NO_OWNER && ownerOf(id,material)==owner)continue;
        if((material&GLASS)!=0u) {
            if(color) {
                uint dye=shadowDye(material);
                if(dye==17u) {
                    // Tinted glass blocks light but is see-through.
                    rayQueryConfirmIntersectionEXT(q);
                    continue;
                }
                // Palette values are sqrt(linear). Entry and exit each carry
                // half the optical depth, so a pane applies its linear RGB once.
                if(dye!=0u)tint*=layerTint(material,dye);
            }
            continue;
        }
        vec2 bary=rayQueryGetIntersectionBarycentricsEXT(q,false);
        if(!acceptShadow(material,id,group,prim,bary,d))continue;
        if(solar && !pairedGrass(material) &&
           (material&(0xff000000u|GLASS|DYNAMIC|METAL|CUTOUT))==(LEAF|CUTOUT)) {
            // Neighbouring leaf blocks can submit the same boundary twice.
            // Keep up to two distinct crossings in any traversal order. Deeper
            // foliage receives diffuse sky scatter instead of a direct beam.
            float t=rayQueryGetIntersectionTEXT(q,false);
            if(any(lessThan(abs(layers-t),vec2(.0003))))continue;
            if(layers.y<0.) {
                float fraction=mix(.59,.29,smoothstep(.8,3.8,t));
#ifdef LAB_PBR
                if(any(notEqual(scene.materials[0],uvec2(0)))) {
                    Vertex a,b,c;
                    triangle(id,group,prim,a,b,c);
                    fraction*=leafChannel(interpUv(a,b,c,bary));
                }
#endif
                layers=vec2(t,layers.x);
                foliage*=min(.79,scatteringGain()*fraction);
                if(foliage>0.)continue;
            }
        }
        rayQueryConfirmIntersectionEXT(q);
    }
    if(rayQueryGetIntersectionTypeEXT(q,true)!=gl_RayQueryCommittedIntersectionNoneEXT)return vec3(0);
    if(!color || all(equal(tint,vec3(1))))return tint*foliage;
    return glassTransmission(tint)*foliage;
}
vec3 beamFilter(vec3 p,vec3 d,float limit,uint owner,uint mask,bool color,uint flags) {
    return beamFilter(p,d,limit,owner,mask,color,flags,0.,false);
}
vec3 beamFilter(vec3 p,vec3 d,float limit,uint owner,uint mask) {
    return beamFilter(p,d,limit,owner,mask,true,shadowFlags(owner));
}
vec3 beamFilter(vec3 p,vec3 d,float limit,uint mask) {
    return beamFilter(p,d,limit,NO_OWNER,mask,true,gl_RayFlagsTerminateOnFirstHitEXT);
}
bool occludedMask(vec3 p,vec3 d,float limit,uint mask) {
    return beamFilter(p,d,limit,NO_OWNER,mask,false,gl_RayFlagsTerminateOnFirstHitEXT).r==0.;
}

float solidDistance(vec3 p,vec3 d,float limit,uint mask) {
    if (limit<2*BIAS) return limit;
    rayQueryEXT q;
    if(any(notEqual(scene.shadows.xy,uvec2(0))))
        rayQueryInitializeEXT(q,accelerationStructureEXT(scene.shadows.xy),gl_RayFlagsNoneEXT,mask,p,BIAS,d,limit);
    else rayQueryInitializeEXT(q,world,gl_RayFlagsNoneEXT,mask,p,BIAS,d,limit);
    while (rayQueryProceedEXT(q)) {
        uint id=rayQueryGetIntersectionInstanceCustomIndexEXT(q,false);
        uint group=rayQueryGetIntersectionGeometryIndexEXT(q,false);
        uint prim=rayQueryGetIntersectionPrimitiveIndexEXT(q,false);
        if(acceptShadow(candidateMaterial(id,group,prim),id,group,prim,rayQueryGetIntersectionBarycentricsEXT(q,false),d))
            rayQueryConfirmIntersectionEXT(q);
    }
    return rayQueryGetIntersectionTypeEXT(q,true)==gl_RayQueryCommittedIntersectionNoneEXT
            ? limit : rayQueryGetIntersectionTEXT(q,true);
}

bool traceSurface(vec3 p,vec3 d,uint mask,float minT,float maxT,bool primary,bool volumes,bool waterSun,float travel,float eyeCos,out Surface hit) {
    rayQueryEXT q;
    Flame front,back;
    front.entry=back.entry=maxT;
    float heat=0.;
    float smokeDistance=maxT,opacity=0.;
    // Only a spectator embedded in solid terrain needs to look out through
    // the back of a cave wall. A section shares one instance across solid,
    // cutout and refractive geometry, so instance-wide culling is unsafe.
    bool inspectShell=primary && mask==WORLD_MASK && spectatorView() && all(equal(p,vec3(0)));
    // At the waterline a zero-distance hit can be rejected by the device.
    // Start just behind the eye and keep all distances relative to the eye.
    float backstep=minT==0.?BIAS:0.;
    rayQueryInitializeEXT(q,world,inspectShell?gl_RayFlagsNoOpaqueEXT:gl_RayFlagsNoneEXT,
                          mask,p-d*backstep,minT+.98*backstep,d,maxT+backstep);
    while (rayQueryProceedEXT(q)) {
        float candidate;
        Flame fire;
        float t=max(0.,rayQueryGetIntersectionTEXT(q,false)-backstep);
        uint id=rayQueryGetIntersectionInstanceCustomIndexEXT(q,false);
        uint group=rayQueryGetIntersectionGeometryIndexEXT(q,false);
        uint prim=rayQueryGetIntersectionPrimitiveIndexEXT(q,false);
#ifdef LOD_PATHS
        if(!OPEN_SKY_RR && (mask&32u)!=0u && (scene.objects[id].z&0x80000000u)!=0u) {
            if(!lodVisibleAir(p+d*t,true)) {
                rayQueryConfirmIntersectionEXT(q);
                heat=0.;
            }
            continue;
        }
#endif
        if(inspectShell && group==0u && scene.objects[id].z!=0u) {
            // The TLAS only translates the section. FaceBakery's original
            // corner winding therefore gives the world-facing normal here.
            Vertex a,b,c;
            triangle(id,group,prim,a,b,c);
            vec3 n=cross(positionOf(b)-positionOf(a),positionOf(c)-positionOf(a));
            if((a.material&(DYNAMIC|GLASS|CUTOUT))==0u && dot(n,d)>=0.) continue;
            rayQueryConfirmIntersectionEXT(q);
            heat=0.;
            continue;
        }
#if defined(TRACE_LAYERS) || defined(TRACE_MIRROR)
        uint raw=candidateMaterial(id,group,prim);
        // Mixed terrain still needs alpha tests. Only a free water face
        // without boat clipping can commit before the material probe.
        if((raw&~(255u<<12u))==(WATER|GLASS) && (scene.water.x&BOATS)==0u) {
            rayQueryConfirmIntersectionEXT(q);
            heat=0.;
            continue;
        }
        if (acceptMaterial(raw,id,group,prim,
#else
        if (acceptMaterial(candidateMaterial(id,group,prim),id,group,prim,
#endif
                           rayQueryGetIntersectionBarycentricsEXT(q,false),false,primary,
                           p+d*t,d,t,candidate,fire)) {
            rayQueryConfirmIntersectionEXT(q);
            heat=candidate;
        } else if(volumes && fire.flags!=0u) {
            // Ignore the bounds as geometry. Continue to the real occluder
            // so flames behind a log, wall or entity stop exactly at it.
            if(fire.entry<front.entry) {
                if(front.entry-fire.entry>.0001)back=front;
                front=fire;
            } else if(fire.entry<back.entry && fire.entry>front.entry+.0001) back=fire;
        } else if(candidate<-.005 && t<smokeDistance) {
            // Resolve just the front puff. Dense campfires cannot turn into
            // solid black walls, or multiply the number of ray queries.
            smokeDistance=t;
            opacity=-candidate;
        }
    }
    bool found=rayQueryGetIntersectionTypeEXT(q,true)!=gl_RayQueryCommittedIntersectionNoneEXT;
    float limit=found?max(0.,rayQueryGetIntersectionTEXT(q,true)-backstep):maxT;
    hit.smoke=smokeDistance<limit?opacity:0.;
    hit.glow=vec4(0);
    hit.fireDepth=0.;
    hit.fireGuide=0u;
#ifdef LOD_PATHS
    hit.blockLight=0.;
    hit.distant=false;
#endif
#ifdef TRACE_FIRE
    if(volumes && front.entry<limit) {
#ifdef SHELTERED
        needsFullTrace=true;
        return false;
#else
#ifdef TORCH_COVERAGE
        // Leave overlapping volumes to the full optical path. In particular
        // a torch behind another flame must not shine through its centre.
        if(mask==WORLD_MASK && (front.owner!=torchOwner || (back.entry<limit && back.owner!=torchOwner)))
            return false;
#endif
        hit.glow=integrateFire(front,p,d,minT,limit,primary);
        hit.fireDepth=min(limit,max(.01,dot(front.center,d)));
        if(primary && scene.oldForward.w>0. && hit.glow.a>.23) {
            bool hand=(front.flags&HAND)!=0u;
            float speed=abs(front.radius.y)*((front.flags&DYNAMIC)!=0u?.93:1.56);
            float depth=hand?0.:hit.fireDepth;
            hit.fireGuide=FIRE_GUIDE|(uint(clamp(round(speed*32.),0.,63.))<<16)|packHalf2x16(vec2(depth,0));
        }
        if(primary && back.entry<limit && hit.glow.a<.97)
            hit.glow+=(1.-hit.glow.a)*integrateFire(back,p,d,minT,limit,false);
#endif
    }
#endif
    if (!found) return false;
    uint id=rayQueryGetIntersectionInstanceCustomIndexEXT(q,true);
    uint prim=rayQueryGetIntersectionPrimitiveIndexEXT(q,true);
#ifdef LOD_PATHS
    // Both source faces and projected patches have flat attributes.
    if(!OPEN_SKY_RR && (mask&32u)!=0u && (scene.objects[id].z&0x80000000u)!=0u) {
        uvec4 entry=scene.objects[id];
        Vertices verts=Vertices(entry.xy);
        uint base=quadBase(entry,rayQueryGetIntersectionGeometryIndexEXT(q,true),prim);
        vec4 material=unpackUnorm4x8(verts.v[base].color);
#ifndef LOD_DIFFUSE
        float footprint=verts.v[base].u;
        material=lodDetail(p+d*limit,material,max(0.,footprint));
#endif
        lodSurface(material,p+d*limit,d,limit,hit);
#ifndef LOD_DIFFUSE
        hit.distant=footprint>=0.;
#endif
        return true;
    }
#endif
    Vertex a,b,c;
    triangle(id,rayQueryGetIntersectionGeometryIndexEXT(q,true),prim,a,b,c);
    vec2 bc=rayQueryGetIntersectionBarycentricsEXT(q,true);
    vec3 weights=vec3(1-bc.x-bc.y,bc);
    vec3 n=normalize(cross(positionOf(b)-positionOf(a),positionOf(c)-positionOf(a)));
    hit.normal=dot(n,d)<0?n:-n;
    hit.face=hit.normal;
    hit.ao=1.;
    hit.lab=vec4(-1.,0.,0.,0.);
    hit.relief=0.;
    hit.reliefSun=1.;
    hit.distance=limit;
#if defined(TRACE_LAYERS) || defined(TRACE_MIRROR)
    // These two paths have no material maps. Only skylight and baked
    // shade are allowed on plain solids. Vanilla crests still need UVs.
    uint surfaceFlags=a.material&~(0xfffu<<12u);
    bool freeWater=(a.material&~(255u<<12u))==(WATER|GLASS) && (!primary || !vanillaWater() || hit.face.y<=.72);
    if(freeWater || surfaceFlags==0u) {
        hit.flags=freeWater?(GLASS|WATER):0u;
        hit.skyAccess=cornerSky(a,b,c,weights);
        hit.shade=freeWater?0.:dot(weights,vec3((uvec3(a.material,b.material,c.material)>>20u)&15u))*(1./15.);
        hit.animated=false;
        hit.owner=NO_OWNER;
        hit.waterline=-1.;
        vec4 tint=unpackUnorm4x8(a.color)*weights.x+unpackUnorm4x8(b.color)*weights.y+unpackUnorm4x8(c.color)*weights.z;
        vec4 albedo=tint;
        if(!freeWater) {
            // Match the full path's projected footprint including the
            // incoming cone through every preceding water interface.
            float pixelWidth=2.*scene.upY.w*hit.distance/float(scene.dims.y);
            float footprint=16.*pixelWidth;
            if(travel>=0.) {
                float cosine=clamp(eyeCos,.125,1.);
                float rows=scene.oldForward.w>0. ? float(scene.dims.w) : float(scene.dims.y);
                pixelWidth=2.*scene.upY.w*(travel+hit.distance)*cosine*sqrt(cosine)/rows;
                footprint=16.*pixelWidth*inversesqrt(max(.05,-dot(d,hit.face)));
            }
            float lod=clamp(log2(max(.6,footprint)),0.,4.);
            albedo*=texel(0u,interpUv(a,b,c,bc),lod);
        }
        hit.base=albedo.rgb*albedo.rgb;
        hit.alpha=albedo.a;
        return true;
    }
#endif
    bool grass=pairedGrass(a.material);
    hit.flags=grass ? a.material&0x3fu : a.material;
    if((hit.flags&DYNAMIC)==0u)hit.flags&=~FRONT_ONLY;
    // Keep integrated foliage diffuse, even in the specialized shore shaders.
    // Only provide a fallback B channel. A real _s overrides it, including B=0.
    uint plant=hit.flags&(0xff000000u|DYNAMIC|GLASS|METAL);
    if(plant==LEAF || plant==HERB) {
        hit.flags&=~(63u<<24);
        hit.lab.b=plant==LEAF?185.:211.;
    } else if(plant==BERRIES)hit.lab.b=211.;
#ifdef SHORE_RECEIVER
    // The integrated path uses both near hits only as diffuse receivers.
    // A real near hit always wins the LOD refinement. Retry the full path
    // before any atlas, overlay or dielectric work on a rejected material.
    const uint complex=GLASS|LAVA|METAL|DYNAMIC|FINISH;
#ifdef INTEGRATED_NATIVE
    if(firstInterface) {
        if((hit.flags&(GLASS|WATER))!=(GLASS|WATER)) {
            needsFullTrace=true;
            return false;
        }
    } else
#endif
    if((hit.flags&complex)!=0u) {
        needsFullTrace=true;
        return false;
    }
    // Make the known-zero bits explicit for constant folding below.
#ifdef INTEGRATED_NATIVE
    if(!firstInterface)
#endif
    hit.flags&=~complex;
#else
    if((hit.flags&(GLASS|FINISH))==FINISH) {
        hit.lab=integratedSurface((hit.flags>>24)&31u);
        hit.flags&=~(63u<<24);
    }
#endif
    // Geometry.cornerMaterial shares bits 12..19 between diffuse sky access
    // and free water surfaces. Strip them before decoding solid interfaces.
    hit.skyAccess=0.;
    hit.shade=0.;
    uint mediumFlags=hit.flags&(GLASS|WATER);
    bool litOre=(hit.flags&(DYNAMIC|GLASS|CUTOUT|(31u<<24)))==(3u<<27) && (hit.flags&(15u<<8))!=0u;
    bool packedLight=litOre || vineLight(hit.flags);
    if(packedLight) {
        // Geometry.cornerTint keeps light ownership in the material word.
        uvec3 levels=uvec3(a.color,b.color,c.color)>>24;
        hit.skyAccess=dot(weights,vec3(levels>>4))*(1./15.);
        hit.shade=dot(weights,vec3(levels&15u))*(1./15.);
    }
    if(!grass && (hit.flags&(LAVA|ICE|DYNAMIC|SEALED|(15u<<8)))==0u &&
       (mediumFlags==0u || mediumFlags==(GLASS|WATER))) {
        hit.skyAccess=cornerSky(a,b,c,weights);
        hit.flags&=~(255u<<12);
        if(mediumFlags==0u) {
            // The same wall can be seen directly or in a pool's reflection.
            // Programs that never read shade eliminate this interpolation.
            uvec3 corners=(uvec3(a.material,b.material,c.material)>>20)&15u;
            hit.shade=dot(weights,vec3(corners))*(1./15.);
            hit.flags&=~(15u<<20);
        }
    }
    // A vanilla animation still advances when the procedural replacement is off.
    // Keep this independent of the material tag which is cleared below.
    uint animation=hit.flags&FIRE_KIND;
    hit.animated=(hit.flags&(DYNAMIC|LAVA))!=0u || (hit.flags&PORTAL_KIND)==NETHER_PORTAL ||
                 animation==FLAME || animation==WICK;
    // Restore the atlas material for every ray, including mirrors and diffuse
    // paths. Leave the emitter's level, owner, glass dye and particle tags intact.
    if((scene.mode.z&VANILLA_LAVA)!=0u)hit.flags&=~LAVA;
    if((scene.mode.z&VANILLA_FIRE)!=0u && (hit.flags&GLASS)==0u && animation!=0u &&
       // The plain torch atlas still needs its hot-texel mask on every ray.
       (hit.flags&(31u<<24))!=TORCH &&
       // Lichen and berries use the two adjacent non-fire tags 30 and 31.
       (hit.flags&LICHEN)!=LICHEN && heat==0.)
        hit.flags&=~(31u<<24);
    hit.owner=ownerOf(id,hit.flags);
    hit.waterline=-1.;
#ifndef SHORE_RECEIVER
    if(glassJoin(hit.flags)) {
        hit.base=cameraDye(hit.flags>>24)*cameraDye((hit.flags>>12)&31u);
        hit.alpha=0.;
        return true;
    }
    if((hit.flags&PORTAL_KIND)==END_PORTAL) {
#ifdef TRACE_PORTALS
        hit.base=endPortalSurface((hit.flags>>17)&127u,uint(a.u),d);
#else
        // Diffuse bounces see the mean colour instead of a random hot star.
        hit.base=vec3(.014,.053,.075);
#endif
        hit.alpha=1.;
        return true;
    }
#ifdef TRACE_FIRE
    // Only dynamic particle sprites are still cutouts.
    if(heat>0. && (hit.flags&(DYNAMIC|PARTICLE))==(DYNAMIC|PARTICLE)) {
        if((hit.flags&PARTICLE_KIND)==SPARK)hit.flags&=~COPPER;
        hit.flags=(hit.flags&~FIRE_KIND)|FLAME;
        hit.base=flameColor(heat*.8,(hit.flags&SOUL)!=0u,(hit.flags&COPPER)!=0u);
        hit.alpha=1.;
        return true;
    }
#endif
    if((hit.flags&ICE)!=0u || (hit.flags&(GLASS|DYNAMIC|FULL_GLASS))==(GLASS|FULL_GLASS)) {
        uint fill=(hit.flags>>12)&63u;
        if(fill>0u) {
            float localY=dot(vec3(a.y,b.y,c.y),weights)-min(a.y,min(b.y,c.y));
            hit.waterline=abs(n.y)>.5?0.:float(fill)/63.-localY;
        }
    }
#endif
    float pixelWidth=2.*scene.upY.w*hit.distance/float(scene.dims.y);
    float footprint=16.*pixelWidth;
    // A pixel subtends a solid angle proportional to cos(view)^3. Project
    // that area onto the face, using the output grid of a working upscaler.
    // Carry the cone through the interface instead of restarting at the bed.
    // Negative travel denotes an independent diffuse bounce.
    if(travel>=0. && (hit.flags&(DYNAMIC|GLASS|WATER|CUTOUT|ICE))==0u) {
        // The cone originates at the pixel even after a ray turns back
        // behind the camera. Its current position no longer gives that angle.
        float cosine=clamp(eyeCos,.125,1.);
        float rows=scene.oldForward.w>0. ? float(scene.dims.w) : float(scene.dims.y);
        pixelWidth=2.*scene.upY.w*(travel+hit.distance)*cosine*sqrt(cosine)/rows;
        footprint=16.*pixelWidth*inversesqrt(max(.05,-dot(d,hit.face)));
    }
    float lod=(hit.flags&DYNAMIC)!=0u ? 0.0 : clamp(log2(max(.6,footprint)),0.0,4.0);
    bool banner=(hit.flags&(DYNAMIC|OVERLAY_MASK))==(DYNAMIC|OVERLAY_MASK);
    vec4 tint=banner ? unpackUnorm4x8(a.color) :
        unpackUnorm4x8(a.color)*weights.x+unpackUnorm4x8(b.color)*weights.y+unpackUnorm4x8(c.color)*weights.z;
    if(packedLight)tint.a=1.;
    // Keep the biome colour independent of the animated atlas and its alpha.
    vec2 uv=interpUv(a,b,c,bc);
    if(primary && vanillaWater() && (hit.flags&(WATER|SEALED|DYNAMIC))==WATER && hit.face.y>.72) {
        // Preserve individual pixels nearby. Fade the high contrast tips as
        // one glancing ray starts to span several texels of the moving sprite.
        float span=footprint/max(.08,-dot(d,hit.face));
        float detail=1.-smoothstep(.7,3.5,span);
        vec4 tile=texel(hit.flags,uv,lod);
        float crest=clamp((luma(tile.rgb)-.64)*2.78,0.,1.);
        hit.shade=clamp(tile.a*1.42,0.,1.)*mix(.06,crest*(.23+.77*crest),detail);
    }
#ifdef LAB_PBR
    if(!banner && !signInk(hit.flags) && !beaconBeam(hit.flags) && !nameLabel(hit.flags))
        labSurface(a,b,c,d,primary,waterSun,pixelWidth,uv,hit);
#endif
#ifdef SHORE_RECEIVER
    // All surviving near surfaces use the block atlas, including cutouts.
    vec4 albedo=(hit.flags&WATER)!=0u?tint:texel(0u,uv,lod)*tint;
#else
    vec4 albedo=(hit.flags&WATER)!=0u?tint:texel(hit.flags,uv,lod)*tint;
    if(beaconBeam(hit.flags)) {
        hit.base=tint.rgb*tint.rgb*mix(vec3(.55),vec3(1.),albedo.rgb);
        hit.alpha=clamp(albedo.a,0.,1.);
        return true;
    }
    uint eyes=(a.material^b.material)>>30;
    if((hit.flags&DYNAMIC)!=0u && eyes!=0u)
        entityEyes(eyes,(b.material>>24)&63u,uv,albedo.rgb,hit.flags);
    if((hit.flags&(GLASS|WATER|ICE))==GLASS) {
        uint dye=hit.flags>>24;
        if(dye>=1u && dye<=16u && (scene.mode.z&(1u<<16))==0u)
            albedo=vec4(glassDye[dye-1u],.67);
        else if(dye==17u) albedo=vec4(glassDye[16],.93);
        else if(dye==0u && albedo.a<.02) albedo=vec4(.97,.99,1,.04);
    }
#endif
    if(grass) {
        vec4 layer=grassLayer(id,prim,a.material,weights,lod,hit.skyAccess);
        albedo.rgb=mix(albedo.rgb,layer.rgb,layer.a);
        albedo.a+=layer.a*(1-albedo.a);
    }
#ifndef SHORE_RECEIVER
    if(nameLabel(hit.flags)) {
        hit.base=albedo.rgb*albedo.rgb;
        hit.alpha=albedo.a;
        return true;
    }
    if(signInk(hit.flags)) {
        hit.flags&=~OVERLAY_MASK;
    } else if(banner) {
        albedo=bannerLayers(id,hit.flags,b.color,uv,albedo);
        hit.flags&=~OVERLAY_MASK;
    } else if((hit.flags&DYNAMIC)!=0u && ((a.material|b.material|c.material)&OVERLAY_MASK)!=0u) {
        vec4 overlay=entityOverlay(a.material)*weights.x+entityOverlay(b.material)*weights.y+entityOverlay(c.material)*weights.z;
        albedo.rgb=mix(overlay.rgb,albedo.rgb,overlay.a);
    }
#endif
    hit.base=albedo.rgb*albedo.rgb;
    hit.alpha=albedo.a;
    return true;
}
bool traceSurface(vec3 p,vec3 d,uint mask,float minT,float maxT,bool primary,bool volumes,out Surface hit) {
    return traceSurface(p,d,mask,minT,maxT,primary,volumes,false,0.,dot(d,scene.forwardFar.xyz),hit);
}
bool traceSurface(vec3 p,vec3 d,uint mask,float minT,float maxT,bool primary,out Surface hit) {
    return traceSurface(p,d,mask,minT,maxT,primary,true,false,0.,dot(d,scene.forwardFar.xyz),hit);
}
bool traceSurface(vec3 p,vec3 d,uint mask,float maxT,out Surface hit) {
    return traceSurface(p,d,mask,BIAS,maxT,false,false,false,-1.,1.,hit);
}
#endif
