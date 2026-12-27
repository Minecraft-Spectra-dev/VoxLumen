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
uvec2 scheduledPixel(){
    if((scene.mode.z&CACHE_REUSE)==0u)return gl_GlobalInvocationID.xy;
    uint slot=gl_WorkGroupID.x*gl_NumWorkGroups.y+gl_WorkGroupID.y;
    uint queue=queueIndex();
    // The padded tail has no valid pixel, even on a partial 8x8 edge.
    if(slot>=noisy.data[queue].w)return uvec2(0x7fffffffu);
    return noisy.data[queue+1u+slot].xy*8u+gl_LocalInvocationID.xy;
}
