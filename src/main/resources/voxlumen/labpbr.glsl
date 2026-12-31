// LabPBR 1.3. MaterialAtlas writes a sparse grid of sprite rectangles followed
// by independent normal and specular sheets. Leaf shadows only need the specular B channel.
layout(buffer_reference,std430,buffer_reference_align=4) readonly buffer LabMaps { uint data[]; };
uvec2 labPair(uint v) { return uvec2(v&65535u,v>>16); }

struct LabGrid {
    ivec2 size;
    uint first,second;
    float blend;
};
LabGrid labGrid(LabMaps maps,uint header,float footprint) {
    uvec2 extent=labPair(maps.data[header]);
    uint offset=0u;
    float span=footprint*float(max(extent.x,extent.y));
    for(int i=0;i<6 && span>1.414 && min(extent.x,extent.y)>1u;i++) {
        offset+=extent.x*extent.y;
        extent>>=1u;
        span*=.5;
    }
    return LabGrid(ivec2(extent),maps.data[header+1]+offset,maps.data[header+2]+offset,
                   float(maps.data[header+3]&255u)/256.);
}
// The unwrapped cell follows the ray across any number of block boundaries.
// Wrap the fetch, never the traversal or the whole Minecraft atlas.
vec4 labTile(LabMaps maps,LabGrid grid,ivec2 cell,bool specular) {
    ivec2 p=ivec2(mod(vec2(cell),vec2(grid.size)));
    uint offset=uint(p.y*grid.size.x+p.x);
    vec4 a=unpackUnorm4x8(maps.data[grid.first+offset]);
    if(grid.blend==0.)return a;
    vec4 b=unpackUnorm4x8(maps.data[grid.second+offset]);
    float blend=grid.blend;
    vec4 c=mix(a,b,blend);
    if(specular) {
        if(max(a.g,b.g)>229.5/255.)c.g=blend<.5?a.g:b.g;
        if((a.b>64.5/255.)!=(b.b>64.5/255.))c.b=blend<.5?a.b:b.b;
    }
    return c;
}

vec4 labRead(LabMaps maps,uint header,vec2 uv,float footprint,bool specular) {
    LabGrid grid=labGrid(maps,header,footprint);
    return labTile(maps,grid,min(ivec2(uv*vec2(grid.size)),grid.size-1),specular);
}

struct LabHit {
    vec2 uv,wall;
    float depth,stepHeight;
    vec4 sampleN;
    vec2 gradient;
};

// Within a bilinear patch, surface depth minus ray depth is quadratic in
// the segment parameter. Find the first root even when both ends are clear.
float labRoot(vec4 heights,vec2 f,vec2 span,float start,float dz) {
    float crossTerm=heights.x-heights.y-heights.z+heights.w;
    vec2 slope=heights.yz-heights.xx;
    float c=heights.x+dot(slope,f)+crossTerm*f.x*f.y-start;
    if(c<=0.)return 0.;
    float b=dot(slope+crossTerm*f.yx,span)-dz;
    float a=crossTerm*span.x*span.y;
    float disc=b*b-4.*a*c;
    if(disc<0.)return 2.;
    float denom=sqrt(disc)-b;
    return denom>=2.*c?2.*c/denom:2.;
}

// Traverse texels, or the bilinear patches between texel centers. The same
// segment test also works in reverse, from a recessed hit toward the light.
bool labIntersect(LabMaps maps,LabGrid grid,bool linear,vec2 uv,vec2 travel,
                  float start,float dz,out LabHit result) {
    vec2 size=vec2(grid.size);
    vec2 from=uv*size-(linear?.5:0.);
    vec2 delta=travel*size;
    ivec2 cell=ivec2(floor(from)),stepDir=ivec2(sign(delta));
    vec2 stride=1./max(abs(delta),vec2(1e-12));
    vec2 edge=mix(fract(from),1.-fract(from),greaterThan(delta,vec2(0)))*stride;
    edge=mix(edge,vec2(1e15),equal(stepDir,ivec2(0)));
    float enter=0.,previousDepth=0.;
    vec2 crossed=vec2(0);
    for(int i=0;i<96;i++) {
        float leave=min(1.,min(edge.x,edge.y));
        vec4 n=labTile(maps,grid,cell,false);
        float depth=start+dz*enter;
        vec2 f=clamp(from+delta*enter-vec2(cell),0.,1.);
        vec2 span=delta*(leave-enter);
        float diff=dz*(leave-enter);
        if(linear) {
            vec4 x=labTile(maps,grid,cell+ivec2(1,0),false);
            vec4 y=labTile(maps,grid,cell+ivec2(0,1),false);
            vec4 xy=labTile(maps,grid,cell+ivec2(1,1),false);
            vec4 h=1.-vec4(n.a,x.a,y.a,xy.a);
            float t=labRoot(h,f,span,depth,diff);
            if(t<=1.) {
                f=clamp(f+t*span,0.,1.);
                result.uv=fract((vec2(cell)+.5+f)/size);
                result.sampleN=mix(mix(n,x,f.x),mix(y,xy,f.x),f.y);
                result.gradient=size*mix(h.yz-h.xx,h.ww-h.zy,f.yx);
                result.wall=vec2(0);
                result.stepHeight=0.;
                result.depth=depth+t*diff;
                return true;
            }
        } else {
            float floorDepth=1.-n.a;
            if(floorDepth<=max(depth,depth+diff)) {
                bool wall=floorDepth<depth;
                float t=wall?enter:(floorDepth-start)/dz;
                // Sample just inside the owning cell at a vertical step.
                vec2 within=clamp(from+delta*t-vec2(cell),.001,.999);
                result.uv=fract((vec2(cell)+within)/size);
                result.sampleN=n;
                result.wall=wall?crossed:vec2(0);
                result.stepHeight=wall?previousDepth-floorDepth:0.;
                result.gradient=vec2(0);
                result.depth=wall?depth:floorDepth;
                return true;
            }
            previousDepth=floorDepth;
        }
        if(leave>=1.)break;
        bvec2 axes=lessThanEqual(edge,vec2(leave));
        ivec2 move=ivec2(axes)*stepDir;
        crossed=-vec2(move);
        enter=leave;
        cell+=move;
        edge+=mix(vec2(0),stride,axes);
    }
    return false;
}

// Resolve the sprite once, using the same atlas bounds for camera and shadow rays.
uint labSprite(LabMaps maps,uvec2 size,vec2 pos,out vec2 start,out vec2 extent) {
    uvec2 cell=min(uvec2(pos),size-1u)/maps.data[3];
    uint entry=maps.data[4u+cell.y*maps.data[2]+cell.x];
    while(entry!=0u) {
        start=vec2(labPair(maps.data[entry]));
        extent=vec2(labPair(maps.data[entry+1]));
        if(all(greaterThanEqual(pos,start)) && all(lessThan(pos,start+extent)))break;
        entry=maps.data[entry+3];
    }
    return entry==0u?0u:maps.data[entry+2];
}

#ifdef LAB_PBR
float leafChannel(vec2 uv) {
    LabMaps maps=LabMaps(scene.materials[0]);
    uvec2 size=uvec2(maps.data[0],maps.data[1]);
    vec2 pos=fract(uv)*vec2(size),start,extent;
    uint pair=labSprite(maps,size,pos,start,extent);
    if(pair==0u)return 1.;
    uint spec=maps.data[pair+1];
    if(spec==0u)return 1.;
    vec4 s=labRead(maps,spec,(pos-start)/extent,0.,true);
    return s.g>=229.5/255. ? 0. : clamp((round(s.b*255.)-65.)/120.,0.,1.);
}
#endif

// Use the actual UV derivatives, including mirrored faces. V increases down
// the PNG, matching the green channel of a DirectX normal map.
void labSurface(Vertex a,Vertex b,Vertex c,vec3 ray,bool primary,bool waterSun,float pixelWidth,inout vec2 uv,inout Surface hit) {
    uint slot=(hit.flags&DYNAMIC)!=0u?(hit.flags>>17)&127u:0u;
    if(slot>=64u || (hit.flags&(WATER|ICE|LAVA))!=0u || (hit.flags&PORTAL_KIND)==NETHER_PORTAL ||
       (hit.flags&(DYNAMIC|PARTICLE))==(DYNAMIC|PARTICLE))return;
    uvec2 address=scene.materials[slot];
    if(all(equal(address,uvec2(0))))return;
    LabMaps maps=LabMaps(address);
    uvec2 size=uvec2(maps.data[0],maps.data[1]);
    vec2 pos=fract(uv)*vec2(size),start,extent;
    uint pair=labSprite(maps,size,pos,start,extent);
    if(pair==0u)return;
    uint normal=maps.data[pair],spec=maps.data[pair+1];
    vec2 local=(pos-start)/extent;
    vec2 scale=vec2(size)/extent;
    vec2 ab=vec2(b.u-a.u,b.v-a.v)*scale,ac=vec2(c.u-a.u,c.v-a.v)*scale;
    vec3 e1=positionOf(b)-positionOf(a),e2=positionOf(c)-positionOf(a);
    float det=ab.x*ac.y-ab.y*ac.x;
    float facing=max(.00001,-dot(hit.face,ray));
    float footprint=pixelWidth;
    if(abs(det)>1e-12) {
        vec3 t=(e1*ac.y-e2*ab.y)/det;
        vec3 v=(e2*ab.x-e1*ac.x)/det;
        vec2 worldSize=max(vec2(.0001),vec2(length(t),length(v)));
        footprint/=min(worldSize.x,worldSize.y)*sqrt(max(.05,facing));
        if(normal!=0u) {
            vec3 tangent=t/worldSize.x;
            vec3 binormal=cross(hit.face,tangent);
            binormal*=sign(dot(binormal,v));
            LabGrid grid=labGrid(maps,normal,footprint);
            vec4 n=labTile(maps,grid,ivec2(local*vec2(grid.size)),false);
            bool linear=(scene.effects&64u)!=0u;
            float amount=float((scene.effects>>7)&63u)*.01;
            vec2 wall=vec2(0),gradient=vec2(0);
            float cavity=1.,wallCoverage=0.;
            // Preserve the silhouette and alpha coverage of cutouts. The
            // eye and the light both trace in the same unwrapped UV metric.
            if(primary && hit.distance<16. && amount>0. && (linear || n.a<1.) &&
                    (hit.flags&(DYNAMIC|CUTOUT|GLASS))==0u) {
                float fade=1.-smoothstep(8.,16.,hit.distance);
                float depthScale=amount*min(worldSize.x,worldSize.y)*fade;
                vec2 view=vec2(dot(ray,tangent),dot(ray,binormal))/worldSize;
                // Bound the workload on grazing views and high resolution maps.
                float span=dot(abs(view)*vec2(grid.size),vec2(1));
                float reach=min(depthScale/facing,90./max(span,.001));
                depthScale=reach*facing;
                LabHit h;
                if(labIntersect(maps,grid,linear,local,view*reach,0.,1.,h)) {
                    local=h.uv;
                    uv=(start+clamp(local*extent,vec2(.001),extent-.001))/vec2(size);
                    n=h.sampleN;
                    wall=h.wall;
                    gradient=h.gradient*depthScale/worldSize;
                    hit.relief=reach*h.depth;
                    float recess=h.depth*depthScale;
                    float texelWidth=min(worldSize.x/float(grid.size.x),worldSize.y/float(grid.size.y));
                    if(h.stepHeight>0.) {
                        // Filter the shading of subpixel risers only. Their UV
                        // and the actual ray intersection stay fixed.
                        float side=abs(dot(view*worldSize,wall));
                        float width=h.stepHeight*depthScale*side/length(vec2(facing,side));
                        wallCoverage=smoothstep(0.,max(pixelWidth,1.e-6),width);
                    }
                    if(recess>0.) {
                        ivec2 pt=ivec2(local*vec2(grid.size));
                        vec4 ring=vec4(labTile(maps,grid,pt+ivec2(1,0),false).a,
                                       labTile(maps,grid,pt-ivec2(1,0),false).a,
                                       labTile(maps,grid,pt+ivec2(0,1),false).a,
                                       labTile(maps,grid,pt-ivec2(0,1),false).a);
                        vec4 slopes=max(vec4(0),ring-(1.-h.depth))*(depthScale/texelWidth);
                        cavity-=dot(slopes*inversesqrt(1.+slopes*slopes),vec4(.18));
                    }
                    vec3 light=scene.sun.y>=0.?scene.sun.xyz:-scene.sun.xyz;
                    if(waterSun && (scene.water.x&WATER_SUN)!=0u)light=sunlightDirection();
                    float above=dot(hit.face,light);
                    if(above<=0.)hit.reliefSun=0.;
                    else if(h.depth>.002 && scene.sun.w>0.) {
                        vec2 sun=vec2(dot(light,tangent),dot(light,binormal))/worldSize;
                        vec2 shift=sun*(recess/above);
                        float path=dot(abs(shift)*vec2(grid.size),vec2(1));
                        float range=min(1.,24./max(.001,path));
                        // Start in the open side of a step. The material color
                        // belongs to the wall, not the cell facing it.
                        vec2 source=local+wall*(.003/vec2(grid.size));
                        LabHit blocker;
                        if(labIntersect(maps,grid,linear,source,shift*range,h.depth-.002,-h.depth*range,blocker))
                            hit.reliefSun=1.-fade;
                    }
                }
            }
            vec2 xy=n.rg*2.-1.;
            xy=mix(xy,vec2(0),lessThan(abs(xy),vec2(.004)));
            float z=sqrt(max(.0001,1.-dot(xy,xy)));
            // Packs often encode the very same bevel in both the normal and
            // height map. Keep detail perpendicular to the slope, but count
            // their shared component once. The UV intersection is unchanged.
            vec2 slope=gradient*z;
            xy+=slope*(1.-clamp(dot(xy,slope)/max(1e-8,dot(slope,slope)),0.,1.));
            vec3 mapped=normalize(tangent*xy.x+binormal*xy.y+hit.face*z);
            if(wallCoverage>0.)mapped=normalize(mix(mapped,normalize(tangent*wall.x+binormal*wall.y),wallCoverage));
            // Rotate back-facing detail toward the viewer without dividing
            // by a vanishing grazing cosine. Preserve true vertical risers.
            float back=dot(mapped,ray);
            float horizon=.18*facing*(1.-wallCoverage);
            hit.normal=normalize(mapped-ray*max(0.,back+horizon));
            hit.ao=n.b*cavity;
            hit.animated=hit.animated || maps.data[normal+3]!=0u;
        }
    }
    if(spec!=0u) {
        vec4 s=labRead(maps,spec,local,footprint,true);
        hit.lab=vec4(s.r,round(s.gb*255.),s.a*(255./254.));
        hit.animated=hit.animated || maps.data[spec+3]!=0u;
        if((hit.flags&GLASS)==0u) {
            hit.flags&=~METAL;
            if(hit.lab.g>=230.)hit.flags|=METAL;
        }
    }
}

float labRoughness(Surface hit) {
    float r=1.-hit.lab.r;
    float alpha=r*r;
    // Thin metal cutouts have unresolved edges. Broaden the specular
    // lobe there without changing the alpha test or the surrounding air.
    if(hit.lab.g>=230. && (hit.flags&CUTOUT)!=0u)alpha=sqrt(alpha*alpha+.0016);
    return alpha;
}
float labPorosity(Surface hit) { return hit.lab.b<=64.?hit.lab.b/64.:0.; }
float labScatter(Surface hit) { return max(0.,(hit.lab.b-65.)/190.); }
vec3 labF0(Surface hit) {
    // ((n-1)^2 + k^2) / ((n+1)^2 + k^2), for the eight LabPBR conductors.
    const vec3 metals[8]=vec3[](
        vec3(0.53123,0.51236,0.49583),
        vec3(0.94423,0.77610,0.37340),
        vec3(0.91230,0.91385,0.91968),
        vec3(0.55560,0.55454,0.55478),
        vec3(0.92595,0.72090,0.50415),
        vec3(0.63248,0.62594,0.64148),
        vec3(0.67885,0.64240,0.58841),
        vec3(0.96200,0.94947,0.92212));
    int id=int(hit.lab.g);
    if(id<230)return vec3(hit.lab.g/255.);
    if(id<238)return metals[id-230]*hit.base;
    return hit.base;
}
vec3 labFresnel(Surface hit,vec3 ray) {
    if(hit.lab.g==0.)return vec3(0);
    vec3 f0=labF0(hit);
    float cosine=clamp(-dot(ray,hit.normal),0.,1.);
    return f0+(max(vec3(1.-labRoughness(hit)),f0)-f0)*pow(1.-cosine,5.);
}
vec3 labReflection(Surface hit,vec3 ray) {
    vec3 r=reflect(ray,hit.normal);
    return dot(r,hit.face)>.001?r:reflect(ray,hit.face);
}
bool labFilteredReflection(Surface hit) {
    return hit.lab.g>=230. && scene.mode.y>1u && ((scene.mode.z&255u)!=0u ||
           (scene.mode.z&RR_MODE_BIT)!=0u || progressiveRendering());
}
const float RESOLVED_SLOPE=.012;
float labGloss(Surface hit,bool filtered) {
    // Without a filtered continuation, approximate the broad lobe with
    // irradiance. Leave some of it visible even on smooth, unpolished metal.
    if(!filtered && hit.lab.g>=230.) {
        float sharp=hit.lab.r*hit.lab.r;
        return (hit.flags&CUTOUT)==0u?sharp:.32*sharp;
    }
    float alpha=labRoughness(hit);
    // The continuation samples the entire GGX distribution. Retain a
    // deterministic image only for a lobe narrower than a resolved slope.
    if(filtered)return 1.-smoothstep(0.,RESOLVED_SLOPE,alpha);
    return RESOLVED_SLOPE*RESOLVED_SLOPE/(RESOLVED_SLOPE*RESOLVED_SLOPE+alpha*alpha);
}
// Ratio of the GGX sun lobe to Lambert lighting, with correlated Smith
// masking. The incident sunlight already includes N.L, visibility and 1/pi.
float labSunLobe(Surface hit,vec3 ray,vec3 light) {
    float nl=dot(hit.normal,light);
    if(nl<=0.)return 0.;
    float nv=max(.001,-dot(hit.normal,ray));
    vec3 halfVector=light-ray;
    float nh2=min(1.,(nv+nl)*(nv+nl)/max(1e-6,dot(halfVector,halfVector)));
    float alpha=labRoughness(hit);
    float a2=min(1.,alpha*alpha+.0016);
    float d=1.-nh2+nh2*a2;
    vec2 cosines=vec2(nl,nv);
    float mask=dot(cosines.yx,sqrt(cosines*cosines*(1.-a2)+a2));
    return min(12.,.5*a2/(d*d*max(.001,mask)));
}
bool labMirror(Surface hit) {
    return hit.lab.g>0. && labGloss(hit,labFilteredReflection(hit))*hit.lab.g>1.5;
}
// A dielectric's reflected energy never becomes white Lambertian light.
// In particular a grazing view must preserve the biome tint of foliage.
vec3 labResponse(Surface hit,vec3 ray,bool filtered,out vec3 reflection) {
    reflection=vec3(0);
    if(hit.lab.r<0.)return hit.base*hit.ao;
    vec3 f=labFresnel(hit,ray);
    float gloss=labGloss(hit,filtered);
    if(gloss*hit.lab.g>1.5)reflection=f*gloss;
    if(hit.lab.g>=230.)return (f-reflection)*hit.ao;
    return hit.base*(1.-f)*hit.ao;
}
vec3 labResponse(Surface hit,vec3 ray) {
    vec3 unused;
    return labResponse(hit,ray,false,unused);
}
