// A crystal is a thin rotating plane. Use its world-space attitude for both
// foreshortening and lighting, independently of the camera and DLSS jitter.
vec2 projectedAxis(vec3 axis,vec2 slope) {
    return vec2(dot(axis,scene.rightX.xyz),dot(axis,scene.upY.xyz))-slope*dot(axis,scene.forwardFar.xyz);
}

// Signed distance to a side branch growing outwards at 60 degrees.
float barb(vec2 p,float start,float span,float width) {
    p.x-=start;
    float u=clamp(.5*p.x+.8660254*p.y,0.,span);
    return length(p-u*vec2(.5,.8660254))-width*(1.-.56*u/span);
}

// Fold into a 30-degree sector. Even at intermediate sizes the open spaces
// between primary arms survive. Add finer needles as the footprint permits.
float crystal(vec2 uv,float pixel,vec3 variety) {
    vec2 q=abs(uv);
    if(q.y>.5773503*q.x)q=abs(vec2(.5*q.x+.8660254*q.y,.8660254*q.x-.5*q.y));
    float along=q.x;
    float width=mix(.049,.104,variety.x);
    float shaft=max(width*(1.10-.69*along),.36*pixel);
    float edge=length(vec2(max(0.,along-.94),q.y))-shaft;
    float d=min(edge,along-(.105+.065*variety.y));
    float fork=.36+.15*variety.y;
    float span=.235+.095*variety.z;
    float branch=max(width*.78,.32*pixel);
    float detail=1.-smoothstep(.18,.39,pixel);
    if(detail>0.) {
        float needles=barb(q,fork,span,branch);
        needles=min(needles,barb(q,.66+.05*variety.z,.15+.082*variety.x,branch*.84)+max(0.,pixel-.126)*.82);
        if(pixel<.16) {
            float inner=barb(q,.235,.13+.05*variety.y,branch*.79);
            needles=min(needles,inner+max(0.,pixel-.074)*1.75);
        }
        d=min(d,needles+(1.-detail)*.24);
        // Wider sector plates between the needles on some crystals.
        float plate=abs(along-.57)+q.y*(.78+.45*variety.z)-.20*variety.x;
        d=min(d,plate+(1.-detail)*.29);
    }
    float cover=1.-smoothstep(-.62*pixel,.62*pixel,d);
    // Retain a crystalline ridge on the spine and translucent tips.
    return cover*(1.-.32*along*along)*(.79+.21*(1.-smoothstep(0.,shaft,q.y)));
}

void flake(vec3 p,vec2 center,float depth,float scale,float phase,float tilt,
           vec4 random,uint key,float strength,vec3 light,int stripe) {
    vec4 grain=unpackUnorm4x8(weatherHash(key^0x7ae68a69u));
    float azimuth=2.*PI*grain.x+.69*sin(tilt);
    float lean=.91+.55*sin(tilt+2.*PI*grain.y);
    float spin=2.*PI*grain.z+phase*float(69u+(key&127u))*(grain.w<.5?-1.:1.);
    vec3 u=vec3(cos(azimuth),0,sin(azimuth));
    vec3 v=vec3(-u.z*cos(lean),sin(lean),u.x*cos(lean));
    vec3 normal=cross(u,v),ray=p/depth;
    float facing=abs(dot(normal,ray));
    if(facing<.10)return;
    vec3 a=u*cos(spin)+v*sin(spin),b=v*cos(spin)-u*sin(spin);
    vec2 slope=(2.*(center+.5)/vec2(scene.dims.zw)-1.)*vec2(scene.rightX.w,scene.upY.w);
    mat2 basis=mat2(projectedAxis(a,slope),projectedAxis(b,slope));
    // Large foreground crystals grow gradually up to an angular limit. Smaller,
    // more distant ones fade out before the gaps collapse to white pinpoints.
    float size=scale*(.022+.048*random.w*random.w);
    float cap=clamp(.035*float(scene.dims.w),17.,64.)*dot(scene.forwardFar.xyz,ray);
    float radius=size*inversesqrt(1.+size*size/(cap*cap));
    float opacity=strength*(.32+.47*random.z)*smoothstep(1.15,3.8,radius)*smoothstep(.10,.5,facing);
    if(opacity<.008)return;
    vec2 extent=radius*sqrt(basis[0]*basis[0]+basis[1]*basis[1])+1.;
    ivec2 lo=max(ivec2(0),ivec2(floor(center-extent)));
    ivec2 hi=min(ivec2(scene.dims.zw)-1,ivec2(ceil(center+extent)));
    if(any(greaterThan(lo,hi)))return;
    mat2 local=inverse(basis)/radius;
    float pixel=max(.89,inversesqrt(abs(determinant(basis))))/radius;
    uint color=packUnorm4x8(vec4(sqrt(.25*light*(1.12+.50*facing)),0));
    for(int y=lo.y+stripe;y<=hi.y;y+=3)for(int x=lo.x;x<=hi.x;x++) {
        vec2 uv=local*(vec2(x,y)-center);
        if(dot(uv,uv)>1.12)continue;
        float mask=crystal(uv,pixel,grain.yzw);
        float t=depth+(radius/scale)*dot(ray,a*uv.x+b*uv.y);
        splat(ivec2(x,y),t,opacity*mask,color);
    }
}
