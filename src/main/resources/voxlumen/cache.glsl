// After the exposure meter, each 8x8 tile has a motion mark, reactive
// material mask, dispatch flag and the number of frames since its last update.
// The age's top bit asks for a redraw after an actor leaves its projection.
uint tileIndex(uvec2 tile){
    return scene.dims.x*scene.dims.y+1u+tile.y*((scene.dims.x+7u)/8u)+tile.x;
}
bool retainedTile(uvec2 tile) {
    if((scene.mode.z&CACHE_REUSE)==0u)return false;
    return noisy.data[tileIndex(tile)].z==0u;
}

uint queueIndex() {
    return tileIndex(uvec2(0u,(scene.dims.y+7u)/8u));
}
#ifdef WRITE_TILE_QUEUE
// When native reuse is off, its metadata can hold an independent water
// list. Put only its four-word dispatch header after the lens history.
uint shoreIndex() { return queueIndex()+1u+queueIndex()-tileIndex(uvec2(0)); }
uint reserveTile(uint queue) {
    // Keep the X dimension of the indirect dispatch below the device
    // limit, even when every pixel needs the full optical path.
    uint slot=atomicAdd(noisy.data[queue].w,1u);
    if((slot&31u)==0u)atomicAdd(noisy.data[queue].x,1u);
    return slot;
}
void appendTile(uvec2 tile) {
    uint queue=queueIndex();
    uint slot=reserveTile(queue);
    noisy.data[queue+1u+slot].xy=tile;
}
#endif
uvec2 queuedPixel() {
    uint slot=gl_WorkGroupID.x*gl_NumWorkGroups.y+gl_WorkGroupID.y;
    uint queue=queueIndex();
    // The padded tail has no valid pixel, even on a partial 8x8 edge.
    if(slot>=noisy.data[queue].w)return uvec2(0x7fffffffu);
    return noisy.data[queue+1u+slot].xy*8u+gl_LocalInvocationID.xy;
}
uvec2 scheduledPixel(){
    if((scene.mode.z&CACHE_REUSE)==0u)return gl_GlobalInvocationID.xy;
    return queuedPixel();
}
