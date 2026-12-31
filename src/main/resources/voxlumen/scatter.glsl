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

int scatterStride(int count) {
    int budget=scene.volumeGrid.z<=12u?4:6;
    return count<=budget?1:count<=2*budget?2:count<=4*budget?4:count<=8*budget?8:16;
}

// Rotate every group of four rays independently. Each 2x2 footprint
// covers the four low phases and each 4x4 tile covers all sixteen.
// The odd depth step visits every phase for every power-of-two stride.
int emitterPhase(uvec2 xy,uint depth) {
    uvec2 tile=xy>>2u;
    uint seed=tile.x*0x9e3779b9u+tile.y*0x85ebca6bu;
    seed=(seed^(seed>>16u))*0x7feb352du;
    uint quad=((xy.x>>1u)&1u)+(xy.y&2u);
    uint lane=((xy.x^xy.y)&1u)+2u*(xy.y&1u);
    uint low=lane^((seed>>(2u*quad))&3u);
    uint high=(quad+low*3u+(seed>>10u))&3u;
    return int((low+4u*high+5u*depth)&15u);
}

// The two words cover the 64 entries in Frame.LIGHTS. Keep nearby lamps
// (including the held light) on every step. Rotate the remaining lights
// across depth and neighboring rays without a frame-dependent selection.
struct Sources { uvec2 mask,nearby; int count; int stride; };
Sources sourcesAlong(vec3 origin,vec3 d,float len) {
    Sources s=Sources(uvec2(0),uvec2(0),0,1);
    if(scene.volumeLight.y<=0.)return s;
    for(int id=0;id<int(scene.lightCount);id++) {
        vec4 source=scene.lights[id].centerPower;
        vec3 r=source.xyz-origin;
        r-=d*clamp(dot(r,d),0.,len);
        float r2=dot(r,r);
        if(source.w*(1.-r2/225.)<=.001*(.65+r2))continue;
        uint bit=1u<<(id&31);
        s.mask[id>>5]|=bit;
        if(r2<=1. || dot(source.xyz,source.xyz)<.1)s.nearby[id>>5]|=bit;
        s.count++;
    }
    // Use power-of-two strides so an id can be selected with one bit mask.
    // A new, distant lamp cannot renumber the other candidates on this ray.
    s.stride=scatterStride(s.count);
    return s;
}

// LightGrid.PER_CELL is 128. Store cell slots in the mask, but always use the
// full light id for the phase so crossing a cell boundary cannot rotate a lamp.
uvec4 scanSources(uvec2 range,vec3 p,int phase,out int stride) {
    uvec4 pending=uvec4(0);
    int count=0;
    for(int i=0;i<int(range.y);i++) {
        int id=lightId(range,i);
        vec4 source=lightAt(id).centerPower;
        vec3 r=source.xyz-p;
        float r2=dot(r,r);
        if(source.w*(1.-r2/225.)<=.001*(.65+r2))continue;
        count++;
        // The final stride is a multiple of every prefix stride. Discard a
        // distant lamp early only if no larger stride could select it either.
        if(((id^phase)&(scatterStride(count)-1))==0 || r2<=1. || dot(source.xyz,source.xyz)<.1)
            pending[i>>5]|=1u<<(i&31);
    }
    stride=scatterStride(count);
    return pending;
}

int countLights(uvec4 bits) {
    ivec4 n=bitCount(bits);
    return n.x+n.y+n.z+n.w;
}

uvec4 gridSources(uvec2 range,vec3 p,int phase,out int stride) {
    if(range.y==0u){stride=1;return uvec4(0);}
    uvec4 info=scene.objects[scene.lightGrid.x-1u];
    uint start=info.w>>8u;
    vec3 offset=uintBitsToFloat(info.xyz);
    ivec3 sub=ivec3(floor((p+offset)*.25));
    ivec3 g=(sub>>2)-ivec3(floor(offset/16.))+SCATTER_SIDE/2;
    if(start==0u || any(greaterThanEqual(uvec3(g),uvec3(SCATTER_SIDE))))
        return scanSources(range,p,phase,stride);
    uint base=start+scatterSection(g);
    ivec3 c=sub&3;
    uint i=base+4u+3u*uint(c.x+4*c.y+16*c.z);
    uvec4 keep=scene.objects[i],inside=scene.objects[i+1u],nearby=scene.objects[i+2u];
    // Only lights crossing the edge of the cell can change the count.
    // When both bounds give the same stride, even that count is irrelevant.
    stride=scatterStride(countLights(inside));
    if(stride!=scatterStride(countLights(keep))) {
        uvec4 partial=keep&~inside;
        for(int j=0;j<4;j++) {
            uint todo=partial[j],live=inside[j];
            while(todo!=0u) {
                int k=findLSB(todo);
                todo&=todo-1u;
                vec4 source=lightAt(lightId(range,j*32+k)).centerPower;
                vec3 r=source.xyz-p;
                float r2=dot(r,r);
                if(source.w*(1.-r2/225.)>.001*(.65+r2))live|=1u<<k;
            }
            keep[j]=live;
        }
        stride=scatterStride(countLights(keep));
    }
    // The original phase test uses the emitter ID, not its cell index.
    // Keep the nearby and held-light exceptions for the exact test below.
    uvec4 sequence=uvec4(~0u);
    for(int j=0;j<findMSB(stride);j++) {
        uvec4 bits=scene.objects[base+uint(j)];
        sequence&=(phase&(1<<j))!=0 ? bits : ~bits;
    }
    return keep & (nearby | sequence);
}

vec3 scatteredLocal(Sources sources,vec3 p,vec3 d,float g,vec3 extinction,int phase) {
    vec3 sum=vec3(0);
    int stride=sources.stride;
    uvec2 range=uvec2(0);
    uvec4 pending;
#ifdef WATER_VOLUME_GRID
    const bool grid=true;
#else
    bool grid=scene.lightGrid.x!=0u;
#endif
    if(grid) {
        range=lightRange(p);
        pending=gridSources(range,p,phase,stride);
    } else {
        uvec2 batch=sources.mask;
        if(stride>1) {
            uint pattern=stride==2?0x55555555u:stride==4?0x11111111u:stride==8?0x01010101u:0x00010001u;
            batch&=uvec2(pattern<<(phase&(stride-1)));
        }
        pending=uvec4(batch|sources.nearby,0u,0u);
    }
    while(any(notEqual(pending,uvec4(0)))) {
        int word=pending.x!=0u?0:pending.y!=0u?1:pending.z!=0u?2:3;
        int bit=findLSB(pending[word]);
        pending[word]&=pending[word]-1u;
        int id=lightId(range,(word<<5)+bit);
        Emitter light=lightAt(id);
        vec3 r=light.centerPower.xyz-p;
        float r2=dot(r,r);
        if(r2>=225. || (grid && light.centerPower.w*(1.-r2/225.)<=.001*(.65+r2)))continue;
        uint exposed=light.tag&63u;
        if(exposed!=0u && visibleFaces(-r,exposed)==0)continue;
        float power=light.centerPower.w*(1.-r2/225.)/(.65+r2);
        if(power<.001)continue;
        power*=smoothstep(.001,.003,power);
        // Blend full sampling at short distances into interleaved sampling.
        // Each light still receives unit weight over one complete cycle.
        if(stride>1 && dot(light.centerPower.xyz,light.centerPower.xyz)>=.1) {
            float weight=((id^phase)&(stride-1))==0?float(stride):0.;
            power*=mix(1.,weight,smoothstep(.25,1.,r2));
            if(power==0.)continue;
        }
        float dist=sqrt(max(1e-8,r2));
        vec3 dir=r/dist;
        uint owner=light.tag>>6;
        bool held=owner==NO_OWNER && dot(light.centerPower.xyz,light.centerPower.xyz)<.1;
        // First-person sources are clamped inside the collision radius. Suppress
        // the artificial veil right at the lens without reducing surface light.
        if(held)power*=.15+.85*smoothstep(.25,1.55,dist);
        vec3 visible=beamFilter(p,dir,dist-BIAS,owner,held?WORLD_MASK:SCENE_MASK);
        // The emitter subtends a finite solid angle close to the light. Broaden
        // the forward lobe there, where the direction to the center is unstable.
        float spread=g*dist*inversesqrt(r2+.65);
        sum+=light.color*visible*exp(-extinction*dist)*(power*scatterPhase(dot(d,dir),spread));
    }
    return sum*scene.volumeLight.y;
}
