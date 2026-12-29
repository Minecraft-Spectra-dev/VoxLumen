// Curved cloud deck below the End and above the daylight world's cloud layer.
// Keep stars in world directions. Only the outer atmosphere follows the limb.
vec3 orbitalStars(vec3 d,vec3 light,bool endSky,float space) {
    vec3 v=vec3(d.z+.52*d.y,d.x,d.y-.27*d.x+.31*d.z)*3.1;
    float cloud=.50*noiseAt(v)+.28*noiseAt(v*2.35)+.15*noiseAt(v*5.6)+.07*noiseAt(v*12.3);
    float dust=max(0.,cloud-.21);
    vec3 bg=endSky ? vec3(.009,.004,.024) : vec3(.00049,.00088,.0028);
    bg+=exp2(-1.6*v.z*v.z)*dust*dust*(endSky ? vec3(.21,.083,.38):vec3(.059,.075,.135));
    float mu=dot(d,light);
    float a=max(0.,1.-mu);
    float moon=endSky ? 0.:smoothstep(.99953,.99965,-mu);
    vec3 star=endSky ? vec3(.5,.52,1.) : vec3(1.,.965,.915);
    float disk=1.-smoothstep(.00035,.00049,a);
    float glow=.015*exp2(-a*35)+.121*exp2(-a*165)+1.54*exp2(-a*1100);
    if(!endSky)glow*=sunHalo();
    float clear=endSky ? 1. : mix(scene.sun.w,1.,space);
    float visibility=endSky ? .81 : .42*mix(1.-daylight(),1.,space);
    vec3 points=stars(d);
    points*=visibility*smoothstep(.008,.18,max(points.r,points.b));
    bg+=points*(1.-moon)*(1.-disk);
    if(!endSky && space<1.) bg=mix(skyRadiance(d),bg,space);
    return bg+clear*(star*(endSky?.1:1.)*(glow+13.*disk)+vec3(.8,1.03,1.51)*moon);
}

// Shade the cloud tops with a finite difference towards the star. Rotate the
// lattice between octaves with a periodic integer transform, and drop detail
// as the projected footprint stretches towards the limb.
vec4 orbitalClouds(vec3 pos,vec3 light,float footprint,bool terrain) {
    if(scene.cloudLayer.w<=0. || scene.cloudLayer.z<=0.) return vec4(0);
    float pixelSize=footprint;
    float f=0., grad=0., amp=.56;
    vec3 drift=vec3(noiseAt(pos+17.2),noiseAt(pos.yzx+9.3),noiseAt(pos.zxy+31.1));
    pos+=.82*(drift-.5);
    vec3 q=normalize(vec3(light.x,.3,light.z));
    int count=min(int(scene.cloudShape.y)+3,8);
    for(int i=0;i<count && footprint<1.45;i++) {
        float a=noiseAt(pos);
        float b=noiseAt(pos+.35*q);
        float w=amp*(1.-smoothstep(.3,1.45,footprint));
        float top=1.-abs(2.*a-1.);
        f+=w*(mix(a,top,.26)-.5);
        grad+=sqrt(w)*mix(a-b,top-1.+abs(2.*b-1.),.26);
        pos=vec3(pos.x*2.+pos.z,pos.y*2.,pos.z*2.-pos.x)+vec3(11.7,2.6,7.3);
        q=vec3(q.x*2.+q.z,q.y*2.,q.z*2.-q.x)*.46;
        footprint*=2.22;
        amp*=.61;
    }
    float v=clamp(.56+.92*f+.52*grad,0.,1.);
    vec3 deck=mix(vec3(.092,.102,.149),vec3(1.44,1.36,1.32),v*v);
    // The opaque backdrop hides empty space. Above actual terrain the same
    // coverage slider must leave gaps, including when the last octave filters out.
    // The folded octave has a positive mean after interpolation. Centre
    // coverage on the slider so a half-covered world still has clear regions.
    float cover=terrain ? smoothstep(-.125,.125,f-.065+.85*(scene.cloudLayer.z-.5))
                        : smoothstep(-.36,.21,f+scene.cloudLayer.z*1.5-.42);
    if(terrain)cover=mix(cover,scene.cloudLayer.z,smoothstep(.45,1.4,pixelSize));
    float opacity=(1.-exp2(-5.5*scene.cloudLayer.w))*smoothstep(0.,.19,scene.cloudLayer.z)*cover;
    return vec4(deck,opacity);
}

// Use one shell for the visible limb and the cloud intersection on real
// terrain. SGVK can place the curvature origin under a detached player.
struct CloudShell {
    float radius, height, cosine, dip;
};
CloudShell cloudShell(vec3 d,bool endSky) {
    float top=scene.cloudLayer.x+scene.cloudLayer.y;
    float h=endSky ? max(1000.,108000.+scene.cloudOrigin.z) : max(scene.cloudOrigin.z-top,1.);
    float R=11300000., cosine=d.y;
    if(!endSky && scene.curve.x>0.) {
        R=scene.curve.x+top-scene.seaLevel;
        vec2 offset=scene.curve.zw-clamp(scene.curve.zw,vec2(-scene.curve.y),vec2(scene.curve.y));
        vec3 eye=vec3(offset.x,R+h,offset.y);
        float r=length(eye);
        cosine=dot(eye,d)/r;
        h+=dot(offset,offset)/(r+eye.y);
    }
    // Factor the discriminant to preserve the rim close to the shell.
    return CloudShell(R,h,cosine,sqrt(h*(2.*R+h))/(R+h));
}
float shellDistance(CloudShell shell,out float incidence) {
    incidence=sqrt(max(0.,(shell.cosine+shell.dip)*(shell.cosine-shell.dip)));
    return shell.height*(1.+shell.radius/(shell.radius+shell.height))/max(.00001,incidence-shell.cosine);
}

vec3 orbitalSky(vec3 d,bool endSky) {
    CloudShell shell=cloudShell(d,endSky);
    float h=shell.height, dip=shell.dip;
    float s=shell.cosine+dip;
    // Switch cloud representations above the layer, then thin the atmosphere
    // independently so the sky at ordinary flight altitudes stays blue.
    float space=endSky ? 1. : smoothstep(3000.,95000.,h);
    vec3 light=scene.sun.xyz;
    float sun=pow(max(dot(d,light),0.),6.);
    float day=endSky?1.:smoothstep(-.18,.105,light.y+dip*.65);
    float dusk=endSky?0.:smoothstep(-.20,-.045,light.y)*(1.-smoothstep(.015,.155,light.y));
    vec3 illumination=mix(vec3(.007,.010,.024)*nightBrightness(),vec3(1.),day);
    illumination=mix(illumination,vec3(.91,.32,.20),dusk*(.22+.7*sun));
    vec3 edge=mix(vec3(.52,.71,1.),vec3(1.4,1.24,1.24),.44+.51*sun);
    // Project the atmospheric thickness into view space. A fixed angular
    // halo would eventually outgrow the entire world when zooming out.
    if(!endSky && scene.curve.x>0.) {
        float r=shell.radius+h;
        float scale=max(1.,dip*r*(r/shell.radius)/520000.);
        s*=scale;
        edge=mix(edge,vec3(.075,.22,.44),space);
    }
    float air=max(0.,s);
    vec3 scatter=vec3(.048,.173,.46)*exp2(-air*24.)+vec3(.012,.022,.039)*exp2(-air*7.);
    scatter+=edge*exp2(-air*75.);
    if(endSky) scatter*=vec3(.67,.51,.98);
    else scatter=skyChroma(scatter)*(atmosphereEnabled()?hazeStrength(molecularDensity()):.42);
    vec3 color;
    if(s>=0.) {
        color=orbitalStars(d,light,endSky,space)*smoothstep(.0,.143,s)+scatter*illumination;
    } else {
        float w;
        float t=shellDistance(shell,w);
        float scale=scene.cloudShape.x/35.;
        vec3 p=d*(t*scale)+vec3(scene.orbit.x,0,scene.orbit.y)+vec3(12.78,2.8,27.43);
        float pixel=2.*scene.upY.w/float(scene.dims.y);
        vec3 sea=endSky ? vec3(.018,.009,.067) : vec3(.025,.084,.19);
        vec4 cloud=orbitalClouds(p,light,pixel*t*scale/max(w,.12),false);
        vec3 c=mix(sea,endSky ? cloud.rgb*vec3(.39,.31,.72) : cloud.rgb,cloud.a);
        vec3 haze=mix(vec3(.71,.85,1.02),vec3(1.4,1.12,1.1),.37+.56*sun);
        if(endSky) haze*=vec3(.65,.44,.96);
        color=mix(c,haze,exp2(s*7.4));
        color=mix(color,scatter,exp2(s*82.))*illumination;
    }
    if(endSky) {
        if(s>0.) color=mix(color,ringSky(d,color),smoothstep(0.,.035,s));
        color*=endSkyFilter();
    }
    return color;
}
