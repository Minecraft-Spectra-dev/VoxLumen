#ifndef BUILD_AIR
readonly
#endif
layout(set=0,binding=9,std430) buffer CloudMap { uvec2 pixels[]; } clouds;
vec4 cloudTexel(int id) {
    uvec2 c=clouds.pixels[id];
    return vec4(unpackHalf2x16(c.x),unpackHalf2x16(c.y));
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
        c+=wy[i]*(wx.x*cloudTexel(row+x.x)+wx.y*cloudTexel(row+x.y)+wx.z*cloudTexel(row+x.z));
    }
    return c;
}
vec4 cloudSample(vec3 d,bool visible) {
    int side=int(scene.cloudShape.z);
    float y=scene.cloudOrigin.z;
    float base=scene.cloudLayer.x, top=cloudCeiling();
    if(side==0 || (d.y<=0 && y<=base) || (d.y>=0 && y>=top)) return vec4(0);
    float norm=max(1e-6,dot(abs(d),vec3(1)));
    vec2 q=d.xz/norm;
    vec2 grid=(vec2(q.x+q.y,q.x-q.y)*.5+.5)*side;
    int offset=d.y<0 && y<top ? side*side : 0;
    if(visible) {
        vec4 c=cloudSmooth(grid,side,offset);
        // Only blend hemispheres within a slab. In the gap, high clouds must
        // stay above the viewer and low clouds below, even near the horizon.
        float edge=abs(d.y)*float(side)*.5/norm;
        bool inside=y>base && y<top && (y<base+scene.cloudLayer.y || y>scene.cloudProfile.x);
        if(inside && edge<1.)
            c=mix(cloudSmooth(grid,side,side*side-offset),c,.5+.5*smoothstep(0.,1.,edge));
        return c;
    }
    // Shadows and light shafts only need a bilinear transmittance.
    vec2 texel=clamp(grid-.5,vec2(0),vec2(float(side-1)-.001));
    ivec2 cell=ivec2(texel);
    int id=CLOUD_BASE+offset+cell.y*side+cell.x;
    vec2 f=fract(texel);
    return mix(mix(cloudTexel(id),cloudTexel(id+1),f.x),
               mix(cloudTexel(id+side),cloudTexel(id+side+1),f.x),f.y);
}
vec4 cloudAt(vec3 d) {return cloudSample(d,true);}

// Direct sun, caustics and suspended particles sample the same advected cloud shadow.
float cloudTransmission(vec3 p,vec3 l,float strength){
    if(scene.cloudShape.z<=0. || strength<=0.)return 1.;
    float height=scene.cloudLayer.x+scene.cloudLayer.y*.4-scene.cloudOrigin.z;
    if(height<=p.y && scene.highCloud.w>0.) height=scene.cloudProfile.x+.5*scene.cloudProfile.y-scene.cloudOrigin.z;
    return height>p.y ? 1.-strength*cloudSample(l*(height-p.y)+p*l.y,false).a:1.;
}
float cloudTransmission(vec3 p,vec3 l){return cloudTransmission(p,l,scene.cloudOrigin.w);}
