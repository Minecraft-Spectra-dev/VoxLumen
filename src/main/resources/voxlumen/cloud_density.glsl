layout(set=0,binding=10) uniform texture3D volume;
layout(set=0,binding=11) uniform sampler linearRepeat;

// Cubic lattice interpolation, one hardware-filtered sample per octave.
float noiseAt(vec3 p) {
    vec3 f=fract(p);
    vec3 coord=floor(p)+f*f*(3-2*f);
    return textureLod(sampler3D(volume,linearRepeat),(coord+.5)/64,0).r;
}

// p.xz repeats after 256 cells. All horizontal transforms preserve that period.
// The weather field is constant up a column. Only the lobes vary through it.
float densityAt(vec3 p,float octaves,float cover) {
    float h=p.y, type=scene.cloudProfile.z;
    if(h<=0. || h>=1.) return 0.;
    if(type==3.) {
        vec2 cell=floor(p.xz*.25);
        BlockBank bank=blockBank(cell,cover);
        float depth=scene.cloudLayer.y*scene.cloudShape.x;
        vec3 q=vec3(p.xz-cell*4.,(h-.5)*depth);
        return bank.opacity*(1.-smoothstep(-.045,.015,blockDistance(q,bank,depth)));
    }
    float bank=float(type==1.), tower=float(type==2.);
    float height=h*(1.+.85*bank);
    vec2 xz=p.xz+vec2(.18,.073)*h;
    float region=noiseAt(vec3(mat2(.5,.25,-.25,.5)*xz,18.));
    float humid=noiseAt(vec3(mat2(1.,-.75,.75,1.)*xz,27.));
    // Humid pockets drive higher updrafts. Keep a shared condensation level
    // but avoid a single ceiling cutting across the whole weather system.
    float weather=mix(region,humid,.39);
    float rise=smoothstep(.28,.83,.74*humid+.26*region);
    float foot=1.-smoothstep(.04,.205,height);
    float cap=smoothstep(.19+.13*tower+.16*rise,.81+.23*rise,height);
    float profile=.42*foot+(.49-.09*tower)*cap;
    float base=1.08*(weather-.563)+.74*(cover-.5)+.08*bank-.033*tower-profile;
    if(base<-.42 || height>=1.) return 0.;

    // The three nearest-feature channels share one filtered lookup. A slow
    // distortion keeps the cell axes and regularly spaced rows out of the sky.
    vec3 q=vec3(xz.x,height*(1.68-.50*tower),xz.y);
    q+=vec3(.36*humid,.89*weather,.29*region);
    vec3 lobes=textureLod(sampler3D(volume,linearRepeat),q*.25+vec3(.1,.35,.42),0.).gba-.48;
    float edge=base+lobes.x*.51+lobes.y*.25*clamp(octaves-1.,0.,1.);
    if(edge<-.145) return 0.;
    float skin=1.-smoothstep(.07,.28,edge);
    float detail=lobes.z*.13*clamp(octaves-2.,0.,1.);
    if(octaves>3. && skin>0.) {
        vec3 small=textureLod(sampler3D(volume,linearRepeat),q.zxy*1.75+.21,0.).gba-.48;
        detail+=dot(small*vec3(.11,.05,.022),clamp(octaves-vec3(3,4,5),0.,1.));
    }
    float body=smoothstep(-.038,.116,edge+detail*skin);
    return body*smoothstep(.04,.16,height)*(1.-smoothstep(.83,1.,height));
}

float lowOptical() {
    return scene.cloudLayer.w*(8.4+(1.-scene.sun.w)*2.+scene.weather.y*3.);
}

// A sheared sheet of ice crystals with crosswind curls. Positions in the
// upper field wrap every 64 cells independently of low cloud scale and wind.
float highDensity(vec3 p,float footprint) {
    float h=p.y;
    if(h<=0. || h>=1.) return 0.;
    float veil=scene.cloudProfile.w;
    vec2 xz=p.xz+vec2(.063,-.028)*h;
    float bank=noiseAt(vec3(xz,3.));
    float area=noiseAt(vec3(mat2(2,1,-1,2)*xz,51.));
    float field=mix(bank,area,.36)+scene.highCloud.z-.99+.14*veil;
    if(field<-.14-.5*(1.12-.86*veil)) return 0.;
    // Skip unresolved bands on long grazing paths. Integer rotations retain
    // the periodic boundary, and each finer band depends only on coarser ones.
    vec3 pass=1.-smoothstep(vec3(.35),vec3(1.2),footprint*vec3(3,8,17));
    float streak=.5;
    if(pass.x>0.) {
        vec2 q=mat2(2,1,-1,2)*xz;
        float curl=noiseAt(vec3(mat2(2,-1,1,2)*q,31.));
        q+=vec2(.42*area,.52*bank+.17*area+.055*curl);
        float ridge=noiseAt(vec3(q*vec2(1,3),12.));
        float wisps=pass.y>0.?noiseAt(vec3(q*vec2(1,8)+.32*ridge,24.)):.5;
        float fine=pass.z>0.?noiseAt(vec3(q*vec2(2,17)+.39*wisps,44.)):.5;
        streak+=dot(vec3(.41,.37,.22)*pass,vec3(ridge,wisps,fine)-.5);
    }
    float ice=smoothstep(-.14,.36,field+(1.12-.86*veil)*(streak-.5));
    return ice*(.45+streak)*smoothstep(.0,.34,h)*(1.-smoothstep(.54,1.,h));
}
float highOptical() {
    return scene.highCloud.w*(.35+.46*scene.cloudProfile.w)*min(1.,scene.cloudLayer.w*1.4);
}

// Only integrate the cloud volume between the ray origin and the nearest surface.
float layerVisibility(vec3 origin,vec3 d,float distance,bool upper) {
    float y=scene.cloudOrigin.z+origin.y;
    vec2 layer=upper ? scene.cloudProfile.xy : scene.cloudLayer.xy;
    float bottom=layer.x, thickness=layer.y;
    float endY=y+d.y*distance;
    if(scene.cloudShape.z==0 || max(y,endY)<=bottom || min(y,endY)>=bottom+thickness) return 1;
    float start=0,end=distance;
    if(abs(d.y)>.00001) {
        float a=(bottom-y)/d.y,b=(bottom+thickness-y)/d.y;
        start=max(0,min(a,b));
        end=min(end,max(a,b));
    }
    float rain=1-scene.sun.w;
    int steps=clamp(int(ceil((end-start)*8/thickness)),1,8);
    float dt=(end-start)/float(steps);
    float density=0;
    for(int i=0;i<steps;i++) {
        vec3 point=origin+d*(start+dt*(i+.5));
        vec2 coord=upper ? scene.highCloud.xy+point.xz/1800. : scene.cloudOrigin.xy+point.xz*scene.cloudShape.x;
        vec3 pos=vec3(coord.x,(scene.cloudOrigin.z+point.y-bottom)/thickness,coord.y);
        density+=upper ? highDensity(pos,dt/900.) : densityAt(pos,
                          int(scene.cloudShape.y),min(1,scene.cloudLayer.z+rain*.28+scene.weather.y*.075));
    }
    return exp(-(upper ? highOptical() : lowOptical())*density*dt/thickness);
}
float cloudVisibility(vec3 origin,vec3 d,float distance) {
    if(scene.cloudShape.z<=0.) return 1.;
    float trans=layerVisibility(origin,d,distance,false);
    if(scene.highCloud.w>0.) trans*=layerVisibility(origin,d,distance,true);
    return trans;
}
