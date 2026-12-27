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

// Clip the local ray against pairs of planes. Crystals taper at both ends.
vec3 rockSurface(vec3 ray,vec3 dv,uint key,bool crystal,float spinAngle,vec3 tint,vec3 light,out float entry) {
    vec3 spin=normalize(vec3(cos(spinAngle),sin(spinAngle),.5+ringRand(key+13u)));
    vec3 x=normalize(cross(spin,vec3(0,1,0)));
    vec3 y=cross(spin,x);
    vec3 n=vec3(0);
    float leave=3.;
    entry=-3.;
    for(int j=0;j<7;j++) {
        float side=ringRand(key+uint(j)*574u+15u);
        vec3 k=j==0?spin:j==1?x:j==2?y:normalize(spin*((j<5?1.:-1.)*(crystal?.49:1.))
                +x*(j%2==1?1.:-1.)+y*(.55+side));
        float extent=crystal?(j==0?.87:j<3?.24:.307):.45+.29*side;
        float dir=dot(k,ray);
        float b=dot(k,dv);
        if(!crystal && j>=3) b+=.28*(ringRand(key+uint(j)*349u)-.5);
        float inv=1./max(abs(dir),1.e-7);
        float offset=-b*(dir<0.?-inv:inv);
        float start=offset-extent*inv;
        if(start>entry) {
            n=dir<0.?k:-k;
            entry=start;
        }
        leave=min(leave,offset+extent*inv);
    }
    if(entry>=leave) {
        entry=4.;
        return vec3(0);
    }
    vec3 local=dv+entry*ray;
    vec3 p=vec3(dot(local,x),dot(local,spin),dot(local,y))+ringRand(key+1u)*53.;
    float tex=noiseAt(p*4.)*.54+noiseAt(p*13.)*.28+noiseAt(p*34.)*.18;
    float l=max(0.,dot(light,n));
    float rim=pow(max(0.,1.+dot(n,ray)),3.);
    if(crystal) return tint*(.32+1.3*l+.42*tex+rim);
    vec3 rock=(.18+1.16*tex)*(.33+.67*ringRand(key+127u))*
        (vec3(.025,.015,.046)+vec3(.075,.043,.14)*max(0.,-n.y)+vec3(.54,.47,.69)*l);
    return rock+vec3(.112,.063,.184)*rim;
}

// Solve the intersection with each circular lane, then test only the angular
// cell at that crossing. Its id follows the orbit, independent of the camera.
vec3 ringRocks(vec3 ray,vec2 center,float height,vec3 color,vec3 light) {
    float rayLen=length(ray.xz);
    if(rayLen<.35) return color;
    vec2 v=ray.xz/rayLen;
    float u=dot(center,v);
    float dist2=dot(center,center)-u*u;
    float slope=ray.y/rayLen;
    if((sqrt(1.27*1.27-dist2)-u)*slope<height-.19 ||
       (sqrt(.71*.71-dist2)-u)*slope>height+.19) return color;
    float nearest=100.;
    float px=2.*scene.upY.w/float(scene.dims.y);
    float phase=scene.orbit.z;
    vec3 glow=vec3(0.);
    vec3 surface=color;
    float alpha=0.;
    for(int i=0;i<32;i++) {
        uint lane=uint(i)*8761137u+2755u;
        float radius=.851+.294*ringRand(lane);
        float dz=sqrt(max(.01,radius*radius-dist2));
        float t=(dz-u)/rayLen;
        float limit=i<3?.101:i<12?.054:.039;
        float count=i<3?42.:i<10?137.:i<18?481.:i<25?1510.:4010.;
        float spacing=2.*PI/count;
        if(abs(t*ray.y-height)>1.2*limit+.48*spacing*(1.+slope) || spacing<px*t*.63) continue;
        vec2 radial=(center+ray.xz*t)/radius;
        float along=atan(radial.y,radial.x)/(2.*PI)+.5;
        float a=fract(along-phase+ringRand(lane+6u))*count;
        uint key=uint(floor(a))*27136933u+lane;
        float pick=ringRand(key+1u);
        // Circumsphere of a rock in the first three slabs has radius <= 1.282.
        // At a grazing crossing reserve the projected distance to the cell edge.
        float size=min((.055+.245*pick*pick)*radius,.31*dz)*spacing;
        if(size<px*t*.18) continue;
        float shift=(.5-fract(a)+.16*(ringRand(key+4u)-.5))*spacing;
        vec2 sc=vec2(cos(shift),sin(shift));
        vec2 orbitDir=radial*sc.x+vec2(-radial.y,radial.x)*sc.y;
        float gap=rift(orbitDir);
        float fade=smoothstep(-.09,.09,.17+.78*gap-ringRand(key+23u));
        if(fade<=0.) continue;
        vec2 pos=orbitDir*radius-center;
        float y=height+(2.*ringRand(key+8u)-1.)*limit*(1.-.58*gap+.2*pick);
        vec3 mid=vec3(pos.x,y,pos.y);
        float z=dot(mid,ray);
        vec3 dv=(z*ray-mid)/size;
        float m=dot(dv,dv);
        bool crystal=ringRand(key+9u)<.135;
        float visible=fade*smoothstep(.18,.94,size/(px*t));
        vec3 tint=mix(vec3(.92,.13,2.1),vec3(.25,.82,2.1),ringRand(key+14u));
        if(crystal && m<2.25 && z<nearest+size)
            glow+=tint*visible*.36*exp2(-2.6*m)*(1.-smoothstep(.20,.42,abs(fract(a)-.5)));
        if(m>1.65 || z-size*1.29>nearest) continue;
        float angle=ringRand(key+5u)*2.*PI+phase*(2.*PI*14.);
        float entry;
        vec3 rock=rockSurface(ray,dv,key,crystal,angle,tint,light,entry);
        float hit=z+entry*size;
        if(entry>=3. || hit>nearest) continue;
        nearest=hit;
        surface=rock;
        alpha=visible;
    }
    return mix(color,surface,alpha)+glow;
}
vec3 ringSky(vec3 d,vec3 bg) {
    vec3 normal=normalize(vec3(-.178,1.,.008));
    vec3 axis=normalize(vec3(1.,.178,0.));
    mat3 basis=mat3(axis,normal,cross(axis,normal));
    vec3 ray=d*basis;
    if(ray.y<.004) return bg;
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
        vec3 q=vec3(radial*17.,r*28.);
        float n=noiseAt(q);
        float dust=.43*n+.31*noiseAt(q*3.8)+.26*noiseAt(q*17.);
        float gap=clamp(broken+.86*(dust-.51),.024,1.);
        float a=width+.011*(n-.5);
        float striae=.29+.45*noiseAt(vec3(2.,4.,r*123.))+.26*noiseAt(vec3(radial*6.,r*391.));
        float core=exp2(-190.*a*a)*.33+exp2(-1800.*a*a)*.5+exp2(-4200.*(a-.082)*(a-.082))*.24;
        float lines=striae*core*(.12+3.*dust*dust);
        vec3 purple=vec3(.36,.153,.8);
        vec3 silver=vec3(1.11,1.04,1.43);
        vec3 lit=mix(purple,silver,clamp(core*1.3+dust-.5,0.,1.));
        color+=gap*(lit*lines+purple*haze*(.07+.16*dust))*(1.5-ray.y*1.55);
    }
    return mix(bg,ringRocks(ray,center,H,color,scene.sun.xyz*basis),smoothstep(.004,.04,ray.y));
}
