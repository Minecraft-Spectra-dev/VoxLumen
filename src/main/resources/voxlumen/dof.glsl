// Binding 13, after the weather and glare planes. Each pair of words stores
// RGBA16F. Alpha is the signed blur radius in output pixels, negative for near.
const float VIEW_MODEL=1024.;
uvec2 halfSize() { return (scene.dims.zw+1u)/2u; }
uvec2 quarterSize() { return (scene.dims.zw+3u)/4u; }
uvec2 dofTiles() { return (scene.dims.zw+15u)/16u; }
uint fullBase() { return glareBase()+2u*glareSize().x*glareSize().y; }
uint halfBase() { return fullBase()+2u*scene.dims.z*scene.dims.w; }
uint blurBase() { return halfBase()+2u*halfSize().x*halfSize().y; }
uint quarterBase() { return blurBase()+4u*halfSize().x*halfSize().y; }
uint tileBase() { return quarterBase()+(scene.dims.w>=792u?2u*quarterSize().x*quarterSize().y:0u); }
bool dofActive() {
    return scene.lens.x>0. && tileBase()+dofTiles().x*dofTiles().y<=uint(layers.pixels.length());
}
vec4 lensSample(uint i) {
    return vec4(unpackHalf2x16(layers.pixels[i]),unpackHalf2x16(layers.pixels[i+1u]));
}
uint fullIndex(uvec2 p) { return fullBase()+2u*(p.y*scene.dims.z+p.x); }
uint halfIndex(uvec2 p) { return p.y*halfSize().x+p.x; }
float blurLimit() { return clamp(.024*float(scene.dims.w),4.,32.); }
#ifdef WRITE_GLARE
void storeLens(uint i,vec4 value) {
    layers.pixels[i]=packHalf2x16(value.xy);
    layers.pixels[i+1u]=packHalf2x16(value.zw);
}
#endif
#ifdef CAPTURE_LENS
void captureLens(uvec2 p,vec3 linear) {
    vec2 inputPos=(vec2(p)+.5)*vec2(scene.dims.xy)/vec2(scene.dims.zw)-scene.jitter.xy;
    ivec2 pixel=clamp(ivec2(inputPos),ivec2(0),ivec2(scene.dims.xy)-1);
    float depth=lensDepth(pixel);
    float focus=scene.lens.y>0.?scene.lens.y:uintBitsToFloat(meterSource.data[exposureIndex()].y);
    // Thin-lens defocus is proportional to the difference of reciprocal depths.
    float aperture=.034*scene.lens.x*float(scene.dims.w)/max(.2,abs(scene.upY.w));
    float radius=clamp(aperture*(focus-depth),-blurLimit(),blurLimit());
    // Reconstruction at a silhouette can put a sharp subject just outside
    // its jittered input footprint. Keep that fringe out of both blur layers.
    if(scene.oldForward.w>0. && depth>=0. && abs(radius)>.5) {
        for(int y=-1;y<=1;y++) for(int x=-1;x<=1;x++) {
            if(x==0 && y==0) continue;
            ivec2 q=clamp(pixel+ivec2(x,y),ivec2(0),ivec2(scene.dims.xy)-1);
            float other=lensDepth(q);
            if(other<0. || abs(aperture*(focus-other))<.5) radius=VIEW_MODEL;
        }
    }
    storeLens(fullIndex(p),vec4(clamp(linear,vec3(0),vec3(65504)),depth<0.?VIEW_MODEL:radius));
}
#endif
