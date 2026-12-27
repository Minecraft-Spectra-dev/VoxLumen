#ifndef BUILD_AIR
readonly
#endif
layout(set=0,binding=9,std430) buffer CloudMap { uvec2 pixels[]; } clouds;
vec4 cloudTexel(int id) {
    uvec2 c=clouds.pixels[id];
    return vec4(unpackHalf2x16(c.x),unpackHalf2x16(c.y));
}
vec4 cloudAt(vec3 d) {
    int side=int(scene.cloudShape.z);
    float y=scene.cloudOrigin.z;
    float base=scene.cloudLayer.x, top=cloudCeiling();
    if(side==0 || (d.y<=0 && y<=base) || (d.y>=0 && y>=top)) return vec4(0);
    vec2 q=d.xz/max(1e-6,dot(abs(d),vec3(1)));
    vec2 texel=(vec2(q.x+q.y,q.x-q.y)*.5+.5)*side-.5;
    texel=clamp(texel,vec2(0),vec2(float(side-1)-.001));
    ivec2 cell=ivec2(texel);
    int id=cell.y*side+cell.x;
    if(d.y<0 && y<top) id+=side*side;
    vec2 f=fract(texel);
    return mix(mix(cloudTexel(id),cloudTexel(id+1),f.x),
               mix(cloudTexel(id+side),cloudTexel(id+side+1),f.x),f.y);
}

// Direct sun, caustics and suspended particles sample the same advected cloud shadow.
float cloudTransmission(vec3 p,vec3 l,float strength){
    if(scene.cloudShape.z<=0. || strength<=0.)return 1.;
    float height=scene.cloudLayer.x+scene.cloudLayer.y*.4-scene.cloudOrigin.z;
    if(height<=p.y && scene.highCloud.w>0.) height=scene.cloudProfile.x+.5*scene.cloudProfile.y-scene.cloudOrigin.z;
    return height>p.y ? 1.-strength*cloudAt(l*(height-p.y)+p*l.y).a:1.;
}
float cloudTransmission(vec3 p,vec3 l){return cloudTransmission(p,l,scene.cloudOrigin.w);}
