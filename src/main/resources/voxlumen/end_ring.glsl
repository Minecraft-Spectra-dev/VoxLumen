// A camera inside an inclined annulus sees its close rim as individual rocks
// and its far rim almost edge-on. Distances here are in mean orbital radii.
float ringRand(uint n) {
    n=(n^(n>>16))*2246822519u;
    n=(n^(n>>13))*3266489917u;
    return float(n^(n>>16))*(1./4294967296.);
}
float rift(vec2 dir) {
    return smoothstep(.061,.185,length(dir-vec2(.391,-.9204)));
}

// Fade unresolved octaves to their mean. The input footprint is measured in
// the same space as p, including the foreshortening of the receiving face.
float ringNoise(vec3 p,float frequency,float footprint) {
    float pass=1.-smoothstep(.36,1.24,frequency*footprint);
    return pass>0. ? .5+pass*(noiseAt(p*frequency)-.5) : .5;
}

// Clip against the original seven slabs. Only sufficiently large rocks need
// additional corner cuts. They slide in from outside the bounding sphere.
vec4 facetedRock(vec3 ray,vec3 dv,uint key,bool crystal,float spinAngle,vec3 tint,vec3 light,
                 float pixel,float detail,out float entry) {
    vec3 spin=normalize(vec3(cos(spinAngle),sin(spinAngle),.5+ringRand(key+13u)));
    vec3 x=normalize(cross(spin,vec3(0,1,0)));
    vec3 y=cross(spin,x);
    float cuts=crystal?0.:smoothstep(4.,15.,detail/pixel);
    vec3 front=vec3(0),back=vec3(0),adjacent=vec3(0);
    float leave=1e8,second=-1e8;
    entry=-1e8;
    for(int j=0;j<(cuts>0.?11:7);j++) {
        float side=ringRand(key+uint(j)*574u+15u);
        vec3 k;
        float extent=crystal?(j==0?.87:j<3?.24:.307):.45+.29*side;
        if(j<3) k=j==0?spin:j==1?x:y;
        else if(j<7) k=normalize(spin*((j<5?1.:-1.)*(crystal?.49:1.))
                +x*(j%2==1?1.:-1.)+y*(.55+side));
        else {
            k=normalize(spin*(j%2==1?1.:-1.)+(j<9?x:y)*(.72+.53*side)+(j<9?y:x)*(side-.5));
            extent=mix(1.31,.53+.19*side,cuts);
        }
        float dir=dot(k,ray);
        float b=dot(k,dv);
        if(!crystal && j>=3 && j<7) b+=.28*(ringRand(key+uint(j)*349u)-.5);
        float inv=1./max(abs(dir),1.e-6);
        float scale=dir<0.?inv:-inv;
        float start=b*scale-extent*inv,stop=b*scale+extent*inv;
        if(start>entry) {
            second=entry; adjacent=front;
            entry=start; front=k*scale;
        } else if(start>second) {
            second=start; adjacent=k*scale;
        }
        if(stop<leave) {leave=stop; back=k*scale;}
    }
    // The difference of the active slab gradients is perpendicular to the
    // ray. Dividing the interval overlap by its length gives silhouette
    // distance in the image plane, including at grazing angles.
    float aa=max(1.e-6,.56*pixel*length(front-back));
    float cover=smoothstep(-aa,aa,leave-entry);
    if(cover<=0.)return vec4(0);
    float seam=max(1.e-6,.56*pixel*length(front-adjacent));
    vec3 n=normalize(mix(normalize(adjacent),normalize(front),smoothstep(-seam,seam,entry-second)));
    entry=clamp(entry,-1.282,1.282);
    vec3 local=dv+entry*ray;
    vec3 p=vec3(dot(local,x),dot(local,spin),dot(local,y))+ringRand(key+1u)*53.;
    float fp=pixel/max(.18,-dot(n,ray));
    float tex=ringNoise(p,4.,fp)*.54+ringNoise(p,13.,fp)*.28+ringNoise(p,34.,fp)*.18;
    if(!crystal && fp<.24) {
        // The three cellular channels share one sample in the rock's rotating
        // basis. Preserve the facets while exposing smaller pits and ridges.
        vec3 cells=textureLod(sampler3D(volume,linearRepeat),p,0.).gba-.46;
        cells*=1.-smoothstep(vec3(.32),vec3(1.2),fp*vec3(5,11,23));
        n=normalize(n+(x*cells.x+y*cells.y+spin*cells.z)*(.28+.23*detail));
        tex=clamp(tex+dot(cells,vec3(.21,.14,.10))*detail,0.,1.);
    }
    float l=max(0.,dot(light,n));
    float rim=pow(clamp(1.+dot(n,ray),0.,1.),3.);
    if(crystal) return vec4(tint*(.32+1.3*l+.42*tex+rim),cover);
    vec3 rock=(.18+1.16*tex)*(.33+.67*ringRand(key+127u))*
        (vec3(.025,.015,.046)+vec3(.075,.043,.14)*max(0.,-n.y)+vec3(.54,.47,.69)*l);
    return vec4(rock+vec3(.112,.063,.184)*rim,cover);
}

// Model rocks in their rotating local frame. The first texture stores
// a smooth lattice and three distances to different sets of cell centers.
float rockCrater(float h) {
    float bowl=smoothstep(.716,.972,h);
    float r=(h-.696)*16.;
    return bowl-.077*max(0.,1.-r*r);
}
float rockField(vec3 p,vec3 seed,float relief) {
    vec3 edge=abs(p);
    float body=mix(length(p),max(edge.x,max(edge.y,edge.z)),.41+.19*seed.z);
    // Project relief radially. The surface stays closed, including where
    // the silhouette crosses a crater on a grazing view.
    vec3 u=p*(.77*inversesqrt(max(.031,dot(p,p))));
    float mass=noiseAt(u*2.1+seed*61.)-.5;
    float ridge=.32-abs(2.*noiseAt(u*5.2+seed.yzx*49.)-1.);
    vec4 cells=textureLod(sampler3D(volume,linearRepeat),u*.36+seed,0.);
    float reliefMap=(.052+.052*seed.x)*rockCrater(cells.g)+.031*rockCrater(cells.b)+.025*(cells.r-.5);
    float rock=body-.758-.245*mass-.079*ridge+relief*reliefMap;
    float fault=dot(p,normalize(vec3(.90,-.65,.5)+seed*.34))-.57-.16*seed.x;
    float clip=max(fault,dot(p,vec3(-.790,.102,-.604))-.52-.22*seed.y);
    clip=max(clip,max(p.z-.60,-p.y-.55)-.11*seed.z);
    return max(length(p)-1.10,max(rock,clip+.045*ridge+.45*relief*reliefMap));
}

vec4 detailedRock(vec3 ray,vec3 dv,uint key,float angle,vec3 light,float pixel,float detail,out float entry) {
    entry=0.;
    vec3 spin=normalize(vec3(cos(angle),sin(angle),.5+ringRand(key+13u)));
    vec3 x=normalize(cross(spin,vec3(0,1,0)));
    mat3 basis=mat3(x,spin,cross(spin,x));
    vec3 seed=vec3(ringRand(key+11u),ringRand(key+121u),ringRand(key+73u));
    vec3 scale=1./(.59+.45*seed.yzx);
    vec3 v=(ray*basis)*scale,o=(dv*basis)*scale;
    float inverseLength=inversesqrt(dot(v,v));
    v*=inverseLength;
    float mid=-dot(o,v);
    vec3 nearest=o+v*mid;
    // A 1.15-radius sphere bounds the 1.10 surface plus its filter.
    // With the largest axis at 1.04 this stays inside the lane bound.
    float radiusSq=1.3225-dot(nearest,nearest);
    if(radiusSq<0.)return vec4(0);
    float halfChord=sqrt(radiusSq);
    float t=mid-halfChord;
    float relief=smoothstep(6.,26.,detail/pixel);
    relief*=1.+.60*max(0.,detail-1.)*smoothstep(24.,64.,1./pixel);
    float best=1.e5,bestT=t,prior=1.,stepSize=0.;
    float aa=max(.0025,pixel*.95);
    // A bounded march finds the near crossing. Two secant estimates
    // refine it without forcing every pixel to step at texture resolution.
    for(int j=0;j<24;j++) {
        float h=rockField(o+t*v,seed,relief);
        if(h<best) {best=h;bestT=t;}
        if(h<=0.) {
            float delta=stepSize*h/max(1.e-5,prior-h);
            float q=rockField(o+(t+delta)*v,seed,relief);
            if(q>0.)bestT=t+delta*(-h)/max(1.e-5,q-h);
            else bestT=t+delta+(stepSize+delta)*q/max(1.e-5,prior-q);
            break;
        }
        if(t>=mid+halfChord)break;
        stepSize=clamp(h*.72,.048,.24);
        prior=h;
        t+=stepSize;
    }
    float alpha=1.-smoothstep(0.,aa,best);
    if(alpha<=0.)return vec4(0);
    entry=bestT*inverseLength;
    vec3 p=o+v*bestT;
    // Tetrahedral samples recover the slope of the actual relief.
    const vec2 k=vec2(1.,-1.);
    float eps=clamp(.58*pixel,.007,.045);
    vec3 grad=k.xyy*rockField(p+k.xyy*eps,seed,relief)+k.yyx*rockField(p+k.yyx*eps,seed,relief)
             +k.yxy*rockField(p+k.yxy*eps,seed,relief)+k.xxx*rockField(p+k.xxx*eps,seed,relief);
    vec3 mainN=normalize(grad+1e-7*p);
    vec3 n=basis*normalize(mainN*scale);
    float limb=smoothstep(.49,.82,length(nearest));
    float footprint=pixel/max(.26,-dot(n,ray));
    vec3 q=p+seed*32.;
    float m=ringNoise(q,4.3,footprint);
    float crust=ringNoise(q,15.,footprint);
    float grit=ringNoise(q,46.,footprint);
    float fleck=ringNoise(q,116.,footprint/max(1.,detail));
    vec3 u=p*(.77*inversesqrt(max(.031,dot(p,p))));
    vec4 rock=textureLod(sampler3D(volume,linearRepeat),u*.36+seed,0.);
    vec3 fine=textureLod(sampler3D(volume,linearRepeat),p*1.46+seed.yzx,0.).gba-.47;
    fine*=1.-smoothstep(vec3(.35),vec3(1.13),footprint*vec3(7.3,16.,33.6));
    vec3 perturb=fine*.57+vec3(crust-.5,grit-.5,fleck-.5)*.73;
    vec3 ns=normalize(n+basis*perturb*min(1.,detail));
    float lambert=max(0.,dot(light,ns));
    float broadLight=max(0.,dot(light,basis*normalize(p*scale)));
    float occlusion=.94-.52*smoothstep(.70,.95,rock.g)-.24*smoothstep(.69,.96,rock.b);
    if(lambert>0. && relief>0.) {
        vec3 l=(light*basis)*scale;
        float h=min(rockField(p+.096*l,seed,relief),rockField(p+.248*l,seed,relief));
        lambert*=mix(1.,.1+.9*smoothstep(-.026,.026,h),min(1.,relief));
    }
    // Fractures and mineral deposits follow the local rock, not the sky.
    float layers=dot(p,vec3(5.,11.,-3.))+.85*m+.31*crust+.12*grit;
    float cleft=abs(fract(layers)-.5);
    float seams=(1.-smoothstep(.018,.09,cleft))*(1.-smoothstep(.016,.061,footprint));
    float chip=ringNoise(q+83.,27.,footprint);
    float deposit=abs(m-.52+.31*(crust-.5)+.10*(chip-.5)+.053*(grit-.5));
    float vein=(1.-smoothstep(.008,.048,deposit))*(1.-smoothstep(.022,.061,footprint));
    float grade=.84+.35*(m-.5)+.37*(crust-.5)+.62*(chip-.5)+.82*(grit-.5)+.65*(fleck-.5);
    grade=clamp(grade+.23*(rock.r-.5)-.31*seams-.22*vein,.20,1.65);
    vec3 base=mix(vec3(.27,.235,.29),vec3(.48,.48,.55),seed.x);
    base=mix(base,vec3(.75,.60,.53),smoothstep(.42,.80,m)*.58);
    vec3 albedo=base*grade;
    float rim=limb*pow(1.-clamp(-dot(n,ray),0.,1.),3.);
    vec3 bounce=vec3(.038,.034,.073)+vec3(.062,.054,.093)*max(0.,-n.y);
    vec3 color=albedo*(bounce+(.28*broadLight+.72*lambert)*vec3(.76,.70,.88))*occlusion;
    color+=vec3(.060,.038,.089)*rim*(.36+.88*crust);
    float silver=vein*smoothstep(.46,.76,crust+.45*(grit-.5));
    color+=vec3(.055,.026,.095)*silver;
    color+=vec3(.042,.026,.074)*seams*smoothstep(.52,.81,chip);
    return vec4(color,alpha);
}

// Distant fragments and crystals keep their cheap analytic intersection.
// Blend premultiplied coverage to avoid a pop at the LOD boundary.
vec4 rockSurface(vec3 ray,vec3 dv,uint key,bool crystal,float angle,vec3 tint,vec3 light,
                 float pixel,float detail,out float entry) {
    float fade=crystal?0.:smoothstep(4.,11.,detail/pixel);
    if(fade<=0.)return facetedRock(ray,dv,key,crystal,angle,tint,light,pixel,detail,entry);
    vec4 full=detailedRock(ray,dv,key,angle,light,pixel,detail,entry);
    if(fade>=1.)return full;
    float t;
    vec4 coarse=facetedRock(ray,dv,key,false,angle,tint,light,pixel,detail,t);
    float a=full.a*fade,b=coarse.a*(1.-fade),w=max(.000001,a+b);
    entry=(entry*a+t*b)/w;
    return vec4((full.rgb*a+coarse.rgb*b)/w,a+b);
}

// Solve the intersection with each circular lane, then test only the angular
// cell at that crossing. Its id follows the orbit, independent of the camera.
vec3 ringRocks(vec3 ray,vec2 center,float height,vec3 color,vec3 light,float px,float detail) {
    float rayLen=length(ray.xz);
    if(rayLen<.35) return color;
    vec2 v=ray.xz/rayLen;
    float u=dot(center,v);
    float dist2=dot(center,center)-u*u;
    float slope=ray.y/rayLen;
    if((sqrt(1.27*1.27-dist2)-u)*slope<height-.19 ||
       (sqrt(.71*.71-dist2)-u)*slope>height+.19) return color;
    float nearest=100.,second=100.;
    float minRadius=.24-.06*detail;
    float lanes=min(32.,10.+22.*detail);
    float phase=scene.orbit.z;
    vec3 glow=vec3(0.);
    vec3 surface=color,underneath=color;
    float alpha=0.;
    for(int i=0;i<int(ceil(lanes));i++) {
        uint lane=uint(i)*8761137u+2755u;
        float radius=.851+.294*ringRand(lane);
        float dz=sqrt(max(.01,radius*radius-dist2));
        float t=(dz-u)/rayLen;
        float limit=i<3?.101:i<12?.054:.039;
        float count=i<3?42.:i<10?137.:i<18?481.:i<25?1510.:4010.;
        float spacing=2.*PI/count;
        if(abs(t*ray.y-height)>1.2*limit+.48*spacing*(1.+slope) || spacing<px*t*minRadius*2.9) continue;
        vec2 radial=(center+ray.xz*t)/radius;
        float along=atan(radial.y,radial.x)/(2.*PI)+.5;
        float a=fract(along-phase+ringRand(lane+6u))*count;
        uint key=uint(floor(a))*27136933u+lane;
        float pick=ringRand(key+1u);
        // Circumsphere of a rock in the first three slabs has radius <= 1.282.
        // At a grazing crossing reserve the projected distance to the cell edge.
        float size=min((.055+.245*pick*pick)*radius,.31*dz)*spacing;
        if(size<px*t*minRadius) continue;
        float shift=(.5-fract(a)+.16*(ringRand(key+4u)-.5))*spacing;
        // |shift| < .087. Evaluate sin and 1-cos directly so distant
        // fragments retain their offset even when cos rounds to 1.
        float sq=shift*shift;
        float sn=shift*(1.-sq*(1./6.-sq/120.));
        float loss=sq*(.5-sq*(1./24.-sq/720.));
        vec2 delta=radial*loss+vec2(radial.y,-radial.x)*sn;
        vec2 orbitDir=radial-delta;
        float gap=rift(orbitDir);
        float fade=smoothstep(-.09,.09,.17+.78*gap-ringRand(key+23u));
        if(fade<=0.) continue;
        float y=height+(2.*ringRand(key+8u)-1.)*limit*(1.-.58*gap+.2*pick);
        // Work relative to the lane crossing instead of subtracting two
        // distant positions and amplifying their cancellation by 1/size.
        vec3 offset=vec3(radius*delta.x,t*ray.y-y,radius*delta.y);
        float alongRay=dot(offset,ray);
        float z=t-alongRay;
        vec3 dv=(offset-ray*alongRay)/size;
        float m=dot(dv,dv);
        bool crystal=ringRand(key+9u)<.135;
        float projected=size/(px*t);
        float visible=fade*smoothstep(minRadius,.94,projected)*min(1.,lanes-float(i));
        vec3 tint=mix(vec3(.92,.13,2.1),vec3(.25,.82,2.1),ringRand(key+14u));
        if(crystal && m<2.25 && z<nearest+size)
            glow+=tint*visible*.36*exp2(-2.6*m)*(1.-smoothstep(.20,.42,abs(fract(a)-.5)));
        if(m>1.65 || z-size*1.29>(alpha>=.999?nearest:second)) continue;
        float exact=smoothstep(.58,1.58,projected);
        float entry=0.;
        vec4 rock=vec4(0);
        if(exact>0.) {
            float angle=ringRand(key+5u)*2.*PI+phase*(2.*PI*14.);
            rock=rockSurface(ray,dv,key,crystal,angle,tint,light,1./projected,detail,entry);
            if(rock.a==0.)entry=0.;
        }
        if(exact<1.) {
            // A subpixel fragment has stable integrated color, not a random
            // bright facet. Preserve projected area as the footprint widens.
            float area=crystal?.16:.42;
            float variance=area+.18/(projected*projected);
            float small=(1.-exact)*(area/variance)*exp(-m/variance);
            vec3 mean=crystal?tint*.83:vec3(.091,.066,.149)*(.33+.67*ringRand(key+127u));
            float weight=small+exact*rock.a;
            rock=vec4((mean*small+rock.rgb*(exact*rock.a))/max(weight,1e-6),weight);
            entry*=exact;
        }
        float opacity=visible*rock.a*(1.-smoothstep(1.45,1.65,m));
        if(opacity<=0.)continue;
        float hit=z+entry*size;
        // At a partially covered edge the next rock must remain visible.
        if(hit<nearest) {
            second=nearest;
            underneath=mix(color,surface,alpha);
            nearest=hit;
            surface=rock.rgb;
            alpha=opacity;
        } else if(hit<second) {
            second=hit;
            underneath=mix(color,rock.rgb,opacity);
        }
    }
    return mix(underneath,surface,alpha)+glow;
}
vec3 ringSky(vec3 d,vec3 bg) {
    vec3 normal=normalize(vec3(-.178,1.,.008));
    vec3 axis=normalize(vec3(1.,.178,0.));
    mat3 basis=mat3(axis,normal,cross(axis,normal));
    vec3 ray=d*basis;
    float detail=endSkyDetail();
    if(ray.y<.004 || detail<=0.) return bg;
    float px=2.*max(scene.upY.w/float(scene.dims.y),scene.rightX.w/float(scene.dims.x));
    vec2 center=vec2(.555,-.325);
    const float H=.155;
    vec2 at=center+ray.xz*(H/ray.y);
    float r=length(at);
    vec2 radial=at/max(r,.001);
    float broken=rift(radial);
    float width=r-1.;
    float haze=exp2(-42.*width*width);
    vec3 color=bg;
    if(haze>.0001) {
        // Project the pixel onto the inclined annulus. The radial footprint
        // grows much faster than the angular one towards the far rim.
        vec2 stretch=vec2(dot(radial,ray.xz),dot(vec2(-radial.y,radial.x),ray.xz))/ray.y;
        vec2 footprint=(px*H/ray.y)*sqrt(1.+stretch*stretch);
        float radialPx=footprint.x,arcPx=footprint.y/max(.01,r);
        float dustPx=max(arcPx*17.,radialPx*28.);
        vec3 q=vec3(radial*17.,r*28.);
        float n=ringNoise(q,1.,dustPx);
        float dust=.43*n+.31*ringNoise(q,3.8,dustPx)+.26*ringNoise(q,17.,dustPx);
        float gap=clamp(broken+.86*(dust-.51),.024,1.);
        float a=width+.011*(n-.5);
        float striae=.29+.45*ringNoise(vec3(2.,4.,r*123.),1.,radialPx*123.)
                +.26*ringNoise(vec3(radial*6.,r*391.),1.,max(arcPx*6.,radialPx*391.));
        // Convolve the thin Gaussian bands with the pixel variance (w²/12).
        const vec3 sharpness=vec3(190.,1800.,4200.);
        vec3 stretch2=1.+(.115525*radialPx*radialPx)*sharpness;
        vec3 offset=vec3(a,a,a-.082);
        float core=dot(exp2(-sharpness*offset*offset/stretch2)*inversesqrt(stretch2),vec3(.33,.5,.24));
        float lines=striae*core*(.12+3.*dust*dust);
        vec3 purple=vec3(.36,.153,.8);
        vec3 silver=vec3(1.11,1.04,1.43);
        vec3 lit=mix(purple,silver,clamp(core*1.3+dust-.5,0.,1.));
        color+=gap*(lit*lines+purple*haze*(.07+.16*dust))*(1.5-ray.y*1.55);
    }
    return mix(bg,ringRocks(ray,center,H,color,scene.sun.xyz*basis,px,detail),
               smoothstep(.004,.04,ray.y)*smoothstep(0.,.15,detail));
}
