#ifndef BUILD_AIR
readonly
#endif
layout(set=0,binding=9,std430) buffer CloudMap { uvec2 pixels[]; } clouds;
vec4 cloudTexel(int id) {
    uvec2 c=clouds.pixels[id];
    return vec4(unpackHalf2x16(c.x),unpackHalf2x16(c.y));
}
// Only the two-deck cloud map uses separate UNORM8 opacities. Sky LUT
// and air columns retain their original half-float layouts in this buffer.
vec4 skyCloudTexel(int id) {
    if(scene.highCloud.w<=0.)return cloudTexel(id);
    uvec2 c=clouds.pixels[id];
    vec2 a=unpackUnorm4x8(c.y).zw;
    return vec4(unpackHalf2x16(c.x),unpackHalf2x16(c.y).x,a.x+a.y*(1.-a.x));
}
// Positive quadratic B-spline weights preserve premultiplied colour and
// opacity, with a continuous slope across texels and no bright edge ringing.
vec3 cloudWeights(float f) {
    return vec3(.5*(1.-f)*(1.-f),.5+f*(1.-f),.5*f*f);
}
vec4 cloudSmooth(vec2 grid,int side,int offset) {
    ivec2 center=ivec2(floor(grid));
    vec2 f=fract(grid);
    vec3 wx=cloudWeights(f.x),wy=cloudWeights(f.y);
    ivec3 x=clamp(center.x+ivec3(-1,0,1),0,side-1);
    vec4 c=vec4(0);
    for(int i=0;i<3;i++) {
        int row=CLOUD_BASE+offset+clamp(center.y+i-1,0,side-1)*side;
        c+=wy[i]*(wx.x*skyCloudTexel(row+x.x)+wx.y*skyCloudTexel(row+x.y)+wx.z*skyCloudTexel(row+x.z));
    }
    return c;
}
vec2 cloudGrid(vec3 d,float side) {
    vec2 q=d.xz/max(1e-6,dot(abs(d),vec3(1)));
    return (vec2(q.x+q.y,q.x-q.y)*.5+.5)*side;
}
vec4 cloudAt(vec3 d) {
    int side=int(scene.cloudShape.z);
    float y=scene.cloudOrigin.z;
    float base=scene.cloudLayer.x, top=cloudCeiling();
    if(side==0 || (d.y<=0 && y<=base) || (d.y>=0 && y>=top))return vec4(0);
    vec2 grid=cloudGrid(d,float(side));
    int offset=d.y<0 && y<top ? side*side : 0;
    vec4 c=cloudSmooth(grid,side,offset);
    // Only blend hemispheres within a slab. In the gap, high clouds must
    // stay above the viewer and low clouds below, even near the horizon.
    float edge=abs(d.y)*float(side)*.5/max(1e-6,dot(abs(d),vec3(1)));
    bool inside=y>base && y<top && (y<base+scene.cloudLayer.y || y>scene.cloudProfile.x);
    if(inside && edge<1.)
        c=mix(cloudSmooth(grid,side,side*side-offset),c,.5+.5*smoothstep(0.,1.,edge));
    return c;
}

float deckAlpha(int id,bool upper) {
    uint word=clouds.pixels[id].y;
    if(scene.highCloud.w<=0.)return unpackHalf2x16(word).y;
    return float((word>>(upper?24u:16u))&255u)/255.;
}

// Inside a deck, the two hemispheres store disjoint parts of the path.
float sliceShadow(vec3 p,vec3 l,float bottom,float top,float fraction,bool upper) {
    float height=mix(bottom,top,fraction);
    vec2 xz=l.xz*(height-p.y)+p.xz*l.y;
    vec3 dir=vec3(xz.x,height*l.y,xz.y);
    int side=int(scene.cloudShape.z);
    int offset=height<0. && scene.cloudOrigin.z<cloudCeiling()?side*side:0;
    vec2 texel=clamp(cloudGrid(dir,float(side))-.5,vec2(0),vec2(float(side-1)-.001));
    ivec2 cell=ivec2(texel);
    int id=CLOUD_BASE+offset+cell.y*side+cell.x;
    vec2 f=fract(texel);
    float a=mix(mix(deckAlpha(id,upper),deckAlpha(id+1,upper),f.x),
                mix(deckAlpha(id+side,upper),deckAlpha(id+side+1,upper),f.x),f.y);
    return a*(1.-smoothstep(bottom,top,p.y));
}

// Share one projection loop across decks. Duplicating both hemispheres
// per deck at every march sample bloats the ray-query shader.
float cloudTransmission(vec3 p,vec3 l,float strength) {
    if(scene.cloudShape.z<=0. || strength<=0.)return 1.;
    float trans=1.;
    int decks=scene.highCloud.w>0.?2:1;
    for(int i=0;i<decks;i++) {
        bool upper=i!=0;
        vec2 slab=upper?scene.cloudProfile.xy:scene.cloudLayer.xy;
        float bottom=slab.x-scene.cloudOrigin.z,top=slab.x+slab.y-scene.cloudOrigin.z;
        if(p.y>=top)continue;
        float fraction=upper?.5:.4;
        // The two hemispheres cover disjoint parts of a deck at eye level.
        if(top>0.)trans*=1.-sliceShadow(p,l,max(0.,bottom),top,fraction,upper);
        if(bottom<0. && p.y<0.)trans*=1.-sliceShadow(p,l,bottom,min(0.,top),fraction,upper);
    }
    return mix(1.,trans,strength);
}
float cloudTransmission(vec3 p,vec3 l){return cloudTransmission(p,l,scene.cloudOrigin.w);}
