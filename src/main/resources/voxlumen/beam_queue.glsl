// Once mirror_links has consumed the last optical path, reuse that storage
// for the qualified-light masks and one result per unresolved shadow.
// The reflected receivers run first. A second batch then reuses the
// payload with its own dispatch counters for primary surface lighting.
layout(buffer_reference,std430,buffer_reference_align=16) buffer BeamList {
    uvec4 reserved[2];
    uint groupsX,groupsY,groupsZ,count;
    uint diffuseX,diffuseY,diffuseZ,diffuseCount;
    uvec4 faceHeader[2];
    uvec4 data[];
};

// The temporary buffer is at most 128 MiB including the header. Its
// 16-byte item offset needs 23 bits, leaving room for all 128 lights.
const uint BEAM_START=0x7fffffu;

// A camera pixel has no ReflectionSite.order. Place its packed interval
// after the full-resolution masks, four per vector.
uint pixelBeamOffset(uint pixels) { return pixels+((pixels+3u)>>2u); }

#if defined(REFLECTION_GATHER) || defined(DIFFUSE_BEAMS)
vec3 gatherLights(uint i,vec3 p,vec3 n,uint mask) {
    ShadowCells grid=ShadowCells(scene.shadows.zw);
    BeamList beams=BeamList(grid.work);
#ifdef DIFFUSE_BEAMS
    const bool temporal=true;
    uint pixel=i;
    uint rows=scene.dims.x*scene.dims.y;
    uint span=beams.data[rows+(i>>2u)][i&3u];
    rows=pixelBeamOffset(rows);
#else
    const bool temporal=false;
    uint pixel=0u;
    ReflectionQueue queue=ReflectionQueue(reflections.address);
    uint rows=min(queue.count,reflections.capacity);
    uint span=queue.sites[i].order;
#endif
    if(span==~0u)return localLight(p,n,pixel,temporal,mask);
    uint cursor=rows+(span&BEAM_START),end=cursor+(span>>23u);
    uint next=cursor<end?beams.data[cursor].w:~0u;
    uvec4 qualified=beams.data[i];
    uvec2 range=lightRange(p);
    vec3 sum=vec3(0);
    for(int base=0;base<int(range.y);base+=32) {
        uint word=qualified[base>>5];
        while(word!=0u) {
            int j=base+findLSB(word);
            word&=word-1u;
            if(uint(j)==next) {
                sum+=uintBitsToFloat(beams.data[cursor++].xyz);
                next=cursor<end?beams.data[cursor].w:~0u;
            } else {
                // Only unoccluded point sources can have a clear bit.
                int id=lightId(range,j);
                sum+=illuminate(p,n,id,pixel+uint(id)*1307u,temporal,mask,true);
            }
        }
    }
    return sum;
}
#endif
