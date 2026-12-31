// One entry per quarter-block receiver cell. Both 64-light groups write
// disjoint words. The table is cleared every frame and never carries history.
// Zero live bits prove no contribution. Clear bits prove unit transmission.
struct ShadowCell { uvec2 liveA,liveB,clearA,clearB; uint key,start,count,pad; };
layout(buffer_reference,std430,buffer_reference_align=16) buffer ShadowCells {
    uint x,y,z,total;
    // Only the layered path uses these three fields. Keep the receiver
    // layout shared by all other optical pipelines unchanged.
    uvec2 work;
    uint pathLimit,beamSlots;
    uint lookup[262144];
    uint bins[8192];
    ShadowCell cells[];
};
// Anchor to the same world phase as lightRange, even across section edges.
vec3 faceShift() {
    return fract(uintBitsToFloat(scene.objects[scene.lightGrid.x-1u].xyz)*4.)*.25;
}
uint patchKey(vec3 p,vec3 n) {
    vec3 sub=p+faceShift();
    ivec3 c=ivec3(floor(sub*4.))+64;
    if(any(greaterThanEqual(uvec3(c),uvec3(128))))return ~0u;
    vec3 f=fract(sub*4.)*.25;
    // Axis-aligned surfaces biased just off a block face occupy a much
    // thinner slab. The full cube is safe for all other normals and biases.
    uint side=0u;
    for(int k=0;k<3;k++) {
        if(n[k]==1. && n[(k+1)%3]==0. && n[(k+2)%3]==0. && f[k]>.00075 && f[k]<.00325)side=1u+uint(2*k);
        if(n[k]==-1. && n[(k+1)%3]==0. && n[(k+2)%3]==0. && f[k]>.24675 && f[k]<.24925)side=2u+uint(2*k);
    }
    return uint(c.x+(c.y<<7)+(c.z<<14))|(side<<21);
}
uint patchHash(uint key){return (key*2654435769u)>>14;}
// An empty, overflowing or colliding bucket is a miss. A receiver on a
// section boundary must also have the exact same ordered emitter list.
uvec4 coveredLights(vec3 p,vec3 n,uvec2 range,out uvec4 clearMask,out uint slot) {
    slot=~0u;
    clearMask=uvec4(0u);
    uint key=patchKey(p,n);
    if(key==~0u)return uvec4(~0u);
    ShadowCells grid=ShadowCells(scene.shadows.zw);
    uint index=grid.lookup[patchHash(key)]-1u;
    if(index>=65535u)return uvec4(~0u);
    ShadowCell cell=grid.cells[index];
    if(cell.key!=key || cell.start!=range.x || cell.count!=range.y)return uvec4(~0u);
    slot=index;
    clearMask=uvec4(cell.clearA,cell.clearB);
    return uvec4(cell.liveA,cell.liveB);
}
uvec4 coveredLights(vec3 p,vec3 n,uvec2 range,out uvec4 clearMask) {
    uint slot;
    return coveredLights(p,n,range,clearMask,slot);
}

uint reflectionIndex() {
    return (gl_WorkGroupID.y*gl_NumWorkGroups.x+gl_WorkGroupID.x)*64u+gl_LocalInvocationIndex;
}
