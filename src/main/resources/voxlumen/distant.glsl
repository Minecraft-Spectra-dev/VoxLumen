#ifdef ORBITAL_SKY
// At orbital heights each SGVK texel can represent thousands of blocks.
// Filter its projected colour without pulling in the clear colour at the edge.
vec3 distantAverage(ivec2 p,ivec2 size,vec3 base,float footprint,float z,uint tag) {
    if(footprint<=64. || tag==7u)return base;
    vec3 sum=4.*base;
    float total=4.;
    for(int y=-1;y<=1;y++)for(int x=-1;x<=1;x++) {
        if(x==0 && y==0)continue;
        ivec2 q=clamp(p+ivec2(x,y),ivec2(0),size-1);
        float other=lodZ(q,false);
        if(other<=0. || abs(other-z)>4.*footprint)continue;
        vec4 adjacent=lodTexel(q,false);
        if((lodData(adjacent)&7u)!=tag)continue;
        vec3 c=adjacent.rgb;
        float w=x*y==0?2.:1.;
        sum+=c*c*w;
        total+=w;
    }
    return mix(base,sum/total,smoothstep(64.,520.,footprint));
}

// Blend adjacent, fixed world scales. Scaling the pattern continuously
// with the eye height would make every formation move during a climb.
vec4 distantClouds(vec3 d,float t,float slope) {
    if(scene.cloudLayer.w<=0. || scene.cloudLayer.z<=0.)return vec4(0);
    float scale=scene.cloudShape.x*(6./35.);
    float area=2.*scene.upY.w*t*scale/(float(scene.dims.y)*max(slope,.12));
    float projected=area*float(scene.dims.y)/float(scene.dims.w);
    float level=clamp(log2(max(1.,projected/.004))/3.,0.,5.);
    float band=floor(level);
    vec2 eye=vec2(scene.weatherOrigin)+scene.weatherOffset;
    vec3 world=d*t+vec3(eye.x,scene.cloudOrigin.z,eye.y);
    // Use a different part of the lattice at each scale. At the origin a
    // single phase would repeat the pattern when the altitude grows eightfold.
    const vec3 shift=vec3(21.41,13.17,27.07);
    vec3 offset=vec3(12.78,2.8,27.43)+band*shift;
    float ratio=exp2(-3.*band);
    vec3 p=world*(scale*ratio);
    // The finest band still follows the wind and needs sub-block precision.
    vec3 fine=band==0. ? d*(t*scale)+vec3(6.*scene.orbit.x,scene.cloudOrigin.z*scale,6.*scene.orbit.y) : p;
    vec4 deck=orbitalClouds(fine+offset,scene.sun.xyz,area*ratio,true);
    deck.rgb*=deck.a;
    float blend=smoothstep(.0,1.,fract(level));
    if(blend>0.) {
        vec4 coarse=orbitalClouds(p*.125+offset+shift,scene.sun.xyz,area*ratio*.125,true);
        coarse.rgb*=coarse.a;
        deck=mix(deck,coarse,blend);
    }
    return deck;
}
#endif

// The ray mesh spans several pixels per quad. Recover contact at voxel
// boundaries from the original, unfiltered depth before any temporal pass.
// Test above the receiver plane so a flat slope cannot shadow itself.
void lodContact(ivec2 c,ivec2 size,vec3 p,float z,float pixel,inout Surface hit) {
    if(pixel>=8.)return;
    vec3 n=hit.face;
    float bias=max(.025,pixel*.1);
    float radius=max(2.,2.5*pixel);
    float amount=0.;
    // Integrate only the lighting normal where a primary sample spans
    // multiple blocks. Keep the actual face for offsets and intersections.
    float coverage=smoothstep(.7,1.9,pixel*float(size.y)/float(scene.dims.w));
    vec3 sum=vec3(0);
    float count=0.;
    const ivec2 ring[4]=ivec2[](ivec2(-1,0),ivec2(1,0),ivec2(0,-1),ivec2(0,1));
    int stride=clamp(int(.65/pixel+.5),1,4);
    for(int i=0;i<4;i++) {
        ivec2 q=clamp(c+stride*ring[i],ivec2(0),size-1);
        float other=lodZ(q,false);
        if(other<=0. || abs(other-z)>=radius)continue;
        vec3 delta=distantPoint(q,size,other)-p;
        float r2=dot(delta,delta);
        float facing=max(0.,dot(delta,n)-bias)*inversesqrt(max(.0001,r2));
        amount+=facing*max(0.,1.-r2/(radius*radius));
        if(coverage>0. && r2<radius*radius) {
            uint face=lodData(lodTexel(q,false))&7u;
            if(face>=6u)continue;
            vec3 v=lodFace(face,p);
            if(dot(v,p)>0.)v=-v;
            if(dot(v,n)<-.05)continue;
            float w=1.-smoothstep(.25,1.,r2/(radius*radius));
            sum+=w*v;
            count+=w;
        }
    }
    float fade=1.-smoothstep(2.,8.,pixel);
    hit.ao*=1.-.16*amount*fade;
    if(count>0.)hit.normal=normalize(mix(n,sum/count,.65*fade*coverage*smoothstep(0.,3.,count)));

    vec3 light=scene.sun.y>=0. ? scene.sun.xyz : -scene.sun.xyz;
    if(dot(n,light)<=0. || scene.sun.w<=0.)return;
    // Short sunward depth tests catch thin ledges between proxy samples.
    // A foreground bank crossing the screen ray is not a local blocker.
    float reach=max(1.,1.25*pixel);
    // A transparent front surface can hide an opaque ledge. Shadow
    // tests must use the opaque layer's own grid, even at half resolution.
    size=lodSize(true);
    ivec2 q;
    for(int i=1;i<=3;i++) {
        vec3 samplePoint=p+light*(float(i)*reach);
        if(!lodProject(samplePoint,size,q))break;
        float other=lodZ(q,true);
        float gap=dot(samplePoint,scene.forwardFar.xyz)-other;
        if(other<=0. || gap<=bias || gap>=reach*1.5)continue;
        vec3 delta=distantPoint(q,size,other)-p;
        // A depth fetch lands at the texel centre. A slope can therefore
        // be in front of the ray without crossing it. Fade partial coverage.
        float above=dot(delta,n);
        if(above<=bias || (lodData(lodTexel(q,true))&7u)==6u)continue;
        float occlusion=smoothstep(bias,bias+.5*pixel,min(gap,above))*(1.-smoothstep(.8,1.5,gap/reach));
        hit.reliefSun=min(hit.reliefSun,1.-occlusion*fade);
        if(occlusion>=1.)break;
    }
}

// An incoming tile can briefly expose the sea bed while SGVK changes
// visibility. Only recover water attested by the uploaded full-detail tile.
// A low terrain height alone is not evidence for a lake or an ocean.
bool seaSurface(vec3 origin,vec3 d,float limit,out float t) {
    if(scene.distantMode!=SG_MATERIALS || (scene.heights.w&1u)==0u || d.y>=-.001)return false;
    t=(scene.seaLevel-1./9.-scene.cloudOrigin.z-origin.y)/d.y;
    if(t<=BIAS || t+.2>=limit || t>scene.forwardFar.w+64.)return false;
    vec3 p=origin+t*d;
    if(scene.curve.x!=0.) {
        vec2 q=p.xz+scene.curve.zw;
        vec2 edge=q-clamp(q,vec2(-scene.curve.y),vec2(scene.curve.y));
        float sag=dot(edge,edge)/scene.curve.x*.5;
        if(abs(sag)>.25)return false;
        t-=sag/d.y;
        if(t<=BIAS || t+.2>=limit)return false;
        p=origin+t*d;
    }
    float inner=max(0.,scene.forwardFar.w-24.);
    if(dot(p,p)<inner*inner)return false;
    ivec2 block=scene.weatherOrigin+ivec2(floor(scene.weatherOffset+p.xz));
    uvec4 page=terrainPage(block,0);
    if(page.w==0u)return false;
    // 512 words of opaque tops and 32 words of 4x4 maxima, then 32 rows.
    uint row=TerrainColumns(scene.heights.xy).words[page.w+544u+uint(block.y&31)];
    return (row&(1u<<uint(block.x&31)))!=0u;
}

// Compare the first visible layer before committing a bed hit in the
// overlap. Real near geometry wins at equal depth and in the interior.
bool lodCamera(ivec2 pixel,vec3 origin,vec3 d,bool found,inout Surface hit) {
    if(!lodEnabled() || !lodMaterials())return false;
    if(found && (hit.distance<=scene.forwardFar.w || (hit.flags&(GLASS|HAND|DYNAMIC))!=0u))return false;
    ivec2 size=lodSize(false);
    vec2 uv=lodCameraUV(pixel);
    ivec2 c=clamp(ivec2(uv*vec2(size)),ivec2(0),size-1);
    float z=lodZ(c,false);
    float forward=dot(scene.forwardFar.xyz,d);
    if(forward<=0.)return false;
    float t=z>0.?(z-dot(origin,scene.forwardFar.xyz))/forward:1.e9;
    if(t<=BIAS)return false;
    vec4 texel=z>0.?lodTexel(c,false):vec4(0);
    bool water=(lodData(texel)&7u)==6u;
    float sea;
    bool recover=!water && seaSurface(origin,d,found?min(t,hit.distance):t,sea);
    // Leave empty pixels to the background's existing sky test.
    if(!recover && (z<=0. || (found && (!water || t+.2>=hit.distance))))return false;
    if(!found && !reachesSky(origin,d,scene.forwardFar.w))return false;
    if(recover) {
        // Use a nearby surface's biome tint when available. The recovered
        // surface continues through the normal wave, reflection and bed paths.
        vec4 tint=vec4(.25,.46,.89,62./255.);
        ivec2 q;
        vec3 p=origin+sea*d;
        vec2 side=normalize(vec2(d.z,-d.x)+vec2(1.e-6,0.));
        for(int i=0;i<2;i++) {
            vec2 delta=side*(i==0?17.:-17.);
            if(!lodProject(p+vec3(delta.x,0.,delta.y),size,q))continue;
            vec4 adjacent=lodTexel(q,false);
            if((lodData(adjacent)&7u)==6u && lodZ(q,false)>0.) {
                tint=adjacent;
                break;
            }
        }
        lodSurface(tint,p,d,sea,hit);
        return true;
    }
    vec3 surface=distantPoint(c,size,z);
    lodSurface(texel,surface,d,t,hit);
    // Fractional scaling can still leave the ray off centre. Re-intersect
    // just that face, never the next bank.
    float footprint=2.*z*scene.upY.w/float(size.y);
    if((lodData(texel)&7u)<6u)lodContact(c,size,surface,z,footprint,hit);
    float slope=dot(hit.face,d);
    if(abs(slope)>.025) {
        float corrected=dot(hit.face,surface-origin)/slope;
        if(corrected>BIAS && abs(corrected-t)<min(.05*t,footprint/abs(slope)))
            hit.distance=corrected;
    }
#ifdef ORBITAL_SKY
    if(scene.orbit.w>0.)hit.base=distantAverage(c,size,hit.base,footprint,z,lodData(texel)&7u);
#endif
    return true;
}

// The ray mesh covers several display pixels per primitive. Correct its
// reflected hit on the full opaque depth layer before evaluating lighting.
// Real geometry, off-screen rays and occluded proxy hits keep their RT result.
bool lodReflection(vec3 p,vec3 d,float minT,bool found,inout Surface hit) {
    if(!lodMesh() || (found && !hit.distant))return found;
    float dz=dot(d,scene.forwardFar.xyz);
    if(dz<=.015)return found;
    float z0=dot(p,scene.forwardFar.xyz);
    float near=scene.forwardFar.w;
    float t;
    if(found)t=hit.distance;
    else {
        // A missing proxy can be a sub-cell ridge. Start at the boundary
        // of the ray-traced world, then follow the depth along the ray.
        float b=dot(p,d),c=dot(p,p)-near*near;
        t=c<0.?sqrt(b*b-c)-b:max(minT,.05*z0);
        if(d.y>0. && scene.heights.w!=0u &&
                scene.cloudOrigin.z+p.y+t*d.y>float(int(scene.heights.z)>>16))return false;
    }
    ivec2 size=lodSize(true);
    float from=minT;
    for(int i=0;i<5;i++) {
        ivec2 q;
        if(!lodProject(p+t*d,size,q))break;
        float z=lodZ(q,true);
        if(z<=0.)break;
        float pixel=max(.02,2.*z*scene.upY.w/float(size.y));
        float gap=z-(z0+t*dz);
        if(!found && gap>pixel*2. && i<3) {
            from=t;
            t+=gap/dz;
            continue;
        }
        vec3 b=distantPoint(q,size,z);
        vec4 texel=lodTexel(q,true);
        uint tag=lodData(texel)&7u;
        if(tag==6u || dot(b,b)<near*near)break;
        vec3 n=lodFace(tag,b);
        float slope=dot(n,d);
        float next=tag!=7u && abs(slope)>.025?dot(b-p,n)/slope:(z-z0)/dz;
        if(next<=minT)break;
        // Accept only a crossing of this texel, not another bank projected
        // onto the same line, or an extrapolated plane beyond a silhouette.
        vec3 error=p+next*d-b;
        float tolerance=1.2*pixel+.02;
        if(dot(error,error)<tolerance*tolerance) {
            if(found && abs(next-hit.distance)>max(1.,pixel*10.))break;
            lodSurface(texel,b,d,next,hit);
            return true;
        }
        if(gap<0. && !found)t=.5*(t+from);
        else {
            if(found && abs(next-hit.distance)>max(1.,pixel*10.))break;
            if(abs(next-t)<.05*pixel)break;
            from=t;
            t=next;
        }
    }
    return found;
}

// Refraction can reach a submerged face only a few texels wide. Refine the
// hardware hit against the unblended bed, or recover it in a gap in the mesh.
// The depth *behind* the water is projected along the transmitted direction.
bool lodBed(vec3 p,vec3 d,float minT,float limit,bool found,inout Surface bed) {
    if(!lodOpaqueLayer() || limit<=minT || (scene.curve.x==0. && d.y>=-.01))return found;
    if(found && (!bed.distant || dot(p+d*bed.distance,p+d*bed.distance)<scene.forwardFar.w*scene.forwardFar.w))return true;
    ivec2 size=lodSize(true);
    float t=found?bed.distance:0.;
    for(int i=0;i<3;i++) {
        ivec2 c;
        if(!lodProject(p+t*d,size,c))break;
        float z=lodZ(c,true);
        if(z<=0.)break;
        vec4 texel=lodTexel(c,true);
        uint tag=lodData(texel)&7u;
        if(tag==6u)break;
        vec3 b=distantPoint(c,size,z);
        if(dot(b,b)<scene.forwardFar.w*scene.forwardFar.w)break;
        // At the limb a neighbouring bed texel can be higher in camera Y
        // while remaining below the water in the local tangent frame.
        vec3 up=lodFace(1u,b);
        float vertical=dot(up,d),height=dot(b-p,up);
        if(vertical>=-.01 || height>=0.)break;
        vec3 n=tag==1u ? up : lodFace(tag,b);
        float slope=dot(n,d);
        float next=slope<-.05?dot(b-p,n)/slope:height/vertical;
        if(next<=minT || next>limit)break;
        float pixel=2.*z*scene.upY.w/float(size.y);
        if(abs(next-t)<max(.035,pixel)) {
            vec3 point=p+next*d;
            if(abs(dot(point,scene.forwardFar.xyz)-z)>.5+pixel*3.)break;
            // At grazing incidence the height estimate can project onto a
            // side wall without ever crossing it. Keep the measured bed.
            if(found && tag>=2u && tag<6u && slope>=-.05 &&
                    abs(dot(point-b,n))>max(.012,z*1.e-6))break;
            lodSurface(texel,b,d,next,bed);
            return true;
        }
        t=next;
    }
    return found;
}

// A complete cloud column is already integrated in the sky map. Use its
// premultiplied light as well as its opacity when looking down onto LODs.
bool crossesClouds(vec3 d,float travel,float distance) {
    return lodEnabled() && travel==0. && distance>scene.forwardFar.w && scene.cloudOrigin.z>scene.cloudLayer.x
            && scene.cloudOrigin.z+d.y*distance<scene.cloudLayer.x;
}

// Integrate only the extra column beyond the ordinary segment. The camera
// and all of its lighting paths then see the same atmospheric throughput.
void distantHaze(vec3 d,float travel,float distance,inout vec3 direct,inout vec3 weight) {
    if(!lodEnabled() || scene.sky.w<.5 || travel+distance<=scene.forwardFar.w)return;
    float haze=fogDensity()*airDensity();
    float slope=abs(d.y);
    float column=min(distance,travel+distance-scene.forwardFar.w)/(1.+abs(distance*d.y)/460.);
    float air=column*haze;
    // Only the far molecular column remains here. The bank grid
    // already contains the path through the low altitude layer.
    // Rain and thunder retain their own, much shorter visibility ranges.
    float optical=2.3*(1.-exp(-air*.00014));
    float visibility=exp(-optical*smoothstep(256.,2048.,column)-air*(.0024*scene.weather.x+.0028*scene.weather.y));
    vec3 fog=skyLight(d,false);
    vec4 layer=vec4(0);
    if(crossesClouds(d,travel,distance) && scene.orbit.w<1.)layer=viewClouds(d,false);
#ifdef ORBITAL_SKY
    float y=scene.cloudOrigin.z;
    if(scene.orbit.w>0. && crossesClouds(d,travel,distance) && d.y<-.001) {
        float h=max(y-scene.cloudLayer.x-scene.cloudLayer.y,1.);
        float t=h/slope;
        float sun=scene.sun.y;
        if(scene.curve.x>0.) {
            CloudShell shell=cloudShell(d,false);
            t=min(distance,shellDistance(shell,slope));
            vec3 up=terrainRotate(vec3(0,1,0),terrainFrame(d*t));
            sun=dot(scene.sun.xyz,up);
        }
        vec4 deck=distantClouds(d,t,slope);
        float day=smoothstep(-.155,.29,sun);
        float dusk=smoothstep(-.31,-.045,sun)*(1.-smoothstep(.025,.36,sun));
        vec3 light=mix(vec3(.007,.010,.024)*nightBrightness(),vec3(1),day);
        light*=mix(vec3(1),vec3(1.3,.72,.42),dusk*(.45+.55*max(dot(d,scene.sun.xyz),0.)));
        float space=smoothstep(25000.,125000.,y);
        vec3 rim=mix(vec3(.52,.71,1.),mix(vec3(.12,.34,.73),vec3(.06,.17,.38),
                smoothstep(.02,.5,slope)),space)*light;
        fog=mix(fog,rim,scene.orbit.w);
        visibility=mix(visibility,exp(-.16*haze/max(slope,.02)),scene.orbit.w);
        deck.rgb*=light;
        layer=mix(layer,deck,scene.orbit.w);
    }
#endif
    direct+=weight*((1.-visibility)*fog+visibility*layer.rgb);
    weight*=visibility*(1.-layer.a);
}

// Only camera rays can use a provider's baked fallback. Keep one sky
// evaluation for all misses, including rays bent by optical interfaces.
vec3 cameraBackground(ivec2 pixel,vec3 d,bool cameraRay,inout float depth,inout uint packed) {
    if(cameraRay && lodEnabled() && !lodMaterials()) {
        ivec2 size=lodSize(false);
        vec2 uv=lodCameraUV(pixel);
        ivec2 c=clamp(ivec2(uv*vec2(size)),ivec2(0),size-1);
        float z=lodZ(c,false);
        if(z>0.) {
            if(scene.distantMode!=0u) {
                depth=length(distantPoint(c,size,z));
                packed=encodeNormal(vec3(0,1,0));
            }
            vec3 baked=lodTexel(c,false).rgb;
            return baked*baked;
        }
    }
    return skyLight(d,true);
}
