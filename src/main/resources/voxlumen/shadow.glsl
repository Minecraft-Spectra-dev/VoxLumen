// The sky test only knows vanilla columns. Opaque LOD geometry can
// still block a beam after it leaves them, notably near sunrise.
#ifdef INTEGRATED_NATIVE
float sunRayExtent(vec3 p,vec3 l) { return min(130.,scene.forwardFar.w); }
uint sunRayMask(uint mask) { return mask; }
bool terrainShadow(vec3 p,vec3 l) { return false; }
#else
float sunRayExtent(vec3 p,vec3 l) {
    float near=min(130.,scene.forwardFar.w);
    if(OPEN_SKY_RR || (scene.effects&(1u<<18))==0u)return near;
    return max(near,(384.-scene.cloudOrigin.z-p.y)/max(.002,l.y-scene.shadow.x));
}
uint sunRayMask(uint mask) { return !OPEN_SKY_RR && (scene.effects&(1u<<18))!=0u ? mask|32u : mask; }

#endif

// Cached top faces also cover hidden and off-screen terrain. Unknown columns
// are transparent. The real TLAS remains authoritative for nearby geometry.
layout(buffer_reference,std430,buffer_reference_align=16) readonly buffer TerrainIndex { uvec4 entries[]; };
layout(buffer_reference,std430,buffer_reference_align=4) readonly buffer TerrainColumns { uint words[]; };

uvec4 terrainPage(ivec2 block,int level) {
    ivec2 tile=block>>(5+level);
    uint h=uint(tile.x)*73856093u ^ uint(tile.y)*19349663u ^ uint(level)*83492791u;
    uint mask=scene.heights.z&65535u;
    uint i=(h^(h>>16))&mask;
    TerrainIndex table=TerrainIndex(scene.heights.xy);
    for(uint n=0u;n<=mask;n++) {
        uvec4 item=table.entries[i];
        if(item.w==0u || (all(equal(item.xy,uvec2(tile))) && (item.z&255u)==uint(level)))return item;
        i=(i+1u)&mask;
    }
    return uvec4(0);
}

int terrainTop(uint start,int index) {
    uint pair=TerrainColumns(scene.heights.xy).words[start+uint(index>>1)];
    return bitfieldExtract(int(pair),(index&1)*16,16);
}

#ifndef INTEGRATED_NATIVE
bool terrainShadow(vec3 p,vec3 l) {
    if(OPEN_SKY_RR || scene.heights.w==0u)return false;
#ifdef LOD_PATHS
    vec3 start=p,direction=l;
#endif
    float height=scene.cloudOrigin.z+p.y;
    if(scene.curve.x!=0.) {
        vec4 basis=terrainFrame(p);
        if(basis.w!=0.) {
            float radius=abs(scene.curve.x), angle=atan(abs(basis.w),basis.z);
            float fold=scene.curve.x<0. ? smoothstep(0.,.6,3.14159265-angle) : 1.;
            if(fold<1.e-5)return false;
            float edge=scene.curve.y*fold;
            vec2 q=p.xz+scene.curve.zw;
            vec2 inner=clamp(q,vec2(-edge),vec2(edge));
            float r=length(q-inner);
            p.xz=inner/fold+basis.xy*(radius*angle)-scene.curve.zw;
            float delta=height-scene.seaLevel;
            height=basis.z>0. ? height+r*basis.w/(1.+basis.z)
                    : scene.seaLevel+sign(scene.curve.x)*(length(vec2(r,radius+sign(scene.curve.x)*delta))-radius);
            l=terrainRotate(l,vec4(basis.xyz,-basis.w));
        }
    }
    if(l.y<=0.)return false;
    float high=float(int(scene.heights.z)>>16);
    if(height>=high || height< -2048.)return false;
    float radius=scene.forwardFar.w;
    // Jump over the full-detail sphere. The height field must not fill its
    // arches, cave openings or overhangs. Keep camera fractions separate
    // from integer block coordinates even at the world border.
    float t=.08;
    float delta=radius*radius-dot(p,p);
    if(delta>0.) {
        float along=dot(p,l);
        t=max(t,sqrt(delta+along*along)-along);
    }
    if(height+t*l.y>=high)return false;
    vec2 pos=p.xz+scene.weatherOffset;
    ivec2 origin=scene.weatherOrigin+ivec2(floor(pos));
    vec2 sub=fract(pos);
    vec2 inv=1./max(abs(l.xz),vec2(1.e-8));
    ivec2 previous=ivec2(-2147483647);
    int level=0, tileShift=5;
    uvec4 page=uvec4(0);
    // The provider's active level can differ from the finest cached
    // level. A dense window also avoids a hash probe per level and tile.
    uint base=(scene.heights.z&65535u)+1u;
    ivec3 window=ivec3(TerrainIndex(scene.heights.xy).entries[base].xyz);
    // A coarse hash page can straddle the window. Visit its entrance
    // once, even if the next page boundary would be far beyond it.
    float entry=-1.;
    if(window.z>0) {
        vec2 center=vec2(((window.xy+window.z/2)<<5)-origin)-sub;
        vec2 toward=mix(-center,center,greaterThanEqual(l.xz,vec2(0)));
        vec2 first=(toward-float(window.z*16))*inv;
        vec2 last=(toward+float(window.z*16))*inv;
        if(max(first.x,first.y)<min(last.x,last.y))entry=max(first.x,first.y);
    }
    for(int step=0;step<56;step++) {
        float y=height+t*l.y+.055;
        if(y>=high)break;
        vec2 local=sub+l.xz*t;
        ivec2 b=origin+ivec2(floor(local));
        if(any(notEqual(previous,b>>tileShift))) {
            uvec2 tile=uvec2((b>>5)-window.xy);
            if(all(lessThan(tile,uvec2(window.z)))) {
                uint at=(base+1u)*4u+2u*(tile.y*uint(window.z)+tile.x);
                TerrainColumns columns=TerrainColumns(scene.heights.xy);
                page.z=columns.words[at];
                page.w=columns.words[at+1u];
                level=int(page.z&255u);
                tileShift=5+int((page.z>>8)&255u);
            } else {
                uint levels=scene.heights.w;
                do {
                    level=findLSB(levels);
                    page=terrainPage(b,level);
                    if(page.w!=0u)break;
                    levels&=levels-1u;
                } while(levels!=0u);
                // A resident child may start before the next coarse tile boundary.
                tileShift=5+(page.w==0u ? findLSB(scene.heights.w) : int((page.z>>8)&255u));
            }
            previous=b>>tileShift;
        }
        // Cross empty tiles in one step, otherwise visit exact cell faces.
        int shift=tileShift;
        if(page.w!=0u && float(int(page.z)>>16)>y) {
            ivec2 cell=(b>>level)&31;
            if(float(terrainTop(page.w+512u,(cell.y>>2)*8+(cell.x>>2)))>y) {
                if(float(terrainTop(page.w,cell.y*32+cell.x))>y) {
#ifdef LOD_PATHS
                    // Height columns are solid down to the ground. Visible
                    // air below a canopy or a cliff is evidence to the contrary.
                    if(!lodMesh() || !lodVisibleAir(start+t*direction,false))return true;
#else
                    return true;
#endif
                }
                shift=min(shift,level);
            } else shift=min(shift,level+2);
        }
        int span=1<<shift;
        vec2 from=vec2(b&(span-1))+fract(local);
        vec2 next=mix(from,vec2(span)-from,greaterThan(l.xz,vec2(0)))*inv;
        // Ignore a stationary axis, even at an exact block boundary. At
        // large distances a fixed epsilon may be smaller than a float step.
        next=mix(next,vec2(1.e30),equal(l.xz,vec2(0)));
        float edge=t+min(next.x,next.y);
        if(t<entry && entry<=edge) {
            edge=entry;
            previous=ivec2(-2147483647);
        }
        t=max(edge+.002,uintBitsToFloat(floatBitsToUint(edge)+1u));
    }
    return false;
}

#endif

// Four interleaved phases sum to one stratified disk under the 3x3 tent.
// Both queues use the original screen pixel so work order and camera
// jitter cannot change the pattern.
vec2 rrSunPattern(ivec2 pixel,bool enabled) {
    if(!enabled)return vec2(0);
    int phase=((pixel.x^pixel.y)&1)*2+(pixel.y&1);
    return vec2((float(phase)+.25)*(PI/6.),wideRrSun());
}

vec3 diskOffset(vec3 dir,int k,int taps,float radius,vec2 pattern) {
    vec3 a=normalize(cross(dir,abs(dir.y)<.9?vec3(0,1,0):vec3(1,0,0)));
    float phi=float(k)*2.39996323;
    float r=sqrt((float(k)+.5)/float(taps));
    if(pattern.y>0.) {
        // j=6,7,8 probes the outer equilateral triangle first. The two
        // inner triangles rotate by 15 and 30 degrees on mixed visibility.
        float turn=pattern.x+float(k)*(2.*PI/3.)+(k>=6?0.:k>=3?PI/12.:PI/6.);
        phi=mix(phi,turn,pattern.y);
        r=mix(r,k>=6?.92:k>=3?.705:.39,pattern.y);
    }
    return (a*cos(phi)+cross(dir,a)*sin(phi))*radius*r;
}
vec3 diskOffset(vec3 dir,int k,int taps,float radius) {
    return diskOffset(dir,k,taps,radius,vec2(0));
}

// Shared by ordinary surfaces and the sunlight samples above the water.
// Trace the outer ring first and fill the disk only on mixed visibility.
vec3 sunDiskVisibilityMask(vec3 p,vec3 l,bool indirect,uint mask,vec2 pattern) {
    uint blur=shadowBudget();
    float radius=scene.shadow.x;
    if(!reachesSky(p,l,min(130.,scene.forwardFar.w)) || terrainShadow(p,l))return vec3(0);
#ifdef SHELTERED
    needsFullTrace=true;
    return vec3(0);
#else
    float limit=sunRayExtent(p,l);
    mask=sunRayMask(mask);
    // The screen mesh can extend a step through its receiver. Keep the
    // original ray origin for real faces, including on a diffuse bounce.
    float proxyMin=0.;
    if((mask&32u)!=0u && scene.lodShift.z>0. && scene.heights.w!=0u && dot(p,p)>scene.forwardFar.w*scene.forwardFar.w) {
        float cell=2.*scene.upY.w*dot(p,scene.forwardFar.xyz)*scene.lodShift.z;
        proxyMin=min(cell,min(3.,length(p)-scene.forwardFar.w));
    }
    // Resolve averages indirect samples over pixels and frames. Draw one
    // point from its 16-point disk, or use the centre for a hard shadow.
#if (defined(INTEGRATED_RR) || defined(INTEGRATED_NATIVE)) && defined(LOD_DIFFUSE)
    // Only filtered bounces reach this variant. Direct light keeps the full disk.
    bool stochastic=blur!=0u;
    int taps=1;
#else
    bool stochastic=blur!=0u && indirect && ((scene.mode.z&255u)!=0u || (scene.mode.z&RR_MODE_BIT)!=0u);
    int taps=stochastic?1:int[](1,3,5,9)[blur];
#endif
    // Test the outer ring first. A boundary between two colors is a
    // penumbra too, even if all three paths are geometrically unblocked.
    vec3 visibility=vec3(0),first=vec3(0);
    bool same=true;
    for(int k=0;k<taps;k++) {
        vec3 d=l;
        if(blur!=0u) {
            int j=stochastic?int(random01()*16):(k<3?taps-3+k:k-3);
            d=normalize(l+diskOffset(l,j,stochastic?16:taps,radius,pattern));
        }
        vec3 v=beamFilter(p,d,limit,NO_OWNER,mask,true,gl_RayFlagsTerminateOnFirstHitEXT,proxyMin,true);
        if(taps==1)return v;
        if(k==0)first=v;
        else if(k<3)same=same && all(equal(v,first));
        if(k==2 && same)return first;
        visibility+=v;
    }
    return visibility/float(taps);
#endif
}
vec3 sunDiskVisibilityMask(vec3 p,vec3 l,bool indirect,uint mask) {
    return sunDiskVisibilityMask(p,l,indirect,mask,vec2(0));
}
