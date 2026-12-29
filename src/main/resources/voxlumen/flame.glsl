vec3 flameColor(float heat,bool soul,bool copper) {
    float core=smoothstep(.47,1.03,heat);
    float shell=smoothstep(.07,.56,heat);
    vec3 ember=vec3(.38,.019,.002),body=vec3(1.72,.208,.009),heart=vec3(3.1,1.08,.226);
    if(soul) {
        ember=vec3(.008,.038,.21);body=vec3(.009,.41,1.08);heart=vec3(.26,1.92,2.65);
    } else if(copper) {
        ember=vec3(.008,.14,.046);body=vec3(.046,.76,.29);heart=vec3(.67,2.12,.87);
    }
    return mix(mix(ember,body,shell),heart,core);
}

// Trace inside the bounds, clipped against the first real surface. Colors
// are premultiplied so the rest of the path can be composited without a
// second world query. Nothing is attached to the six faces of the bounds.
vec4 integrateFire(Flame fire,vec3 origin,vec3 ray,float nearT,float farT,bool primary) {
    vec3 o=-fire.center,d=ray,r=fire.radius;
    uint kind=fire.flags&FIRE_KIND;
    bool wick=kind==WICK || kind==ITEM_TORCH;
    bool actor=(fire.flags&DYNAMIC)!=0u && !wick;
    if(kind==ITEM_TORCH) {
        float halfHeight=length(r);
        vec3 up=r/halfHeight;
        vec3 side=normalize(cross(up,abs(up.x)<.85?vec3(1,0,0):vec3(0,0,1)));
        mat3 basis=mat3(side,up,cross(side,up));
        o=o*basis;
        d=d*basis;
        r=halfHeight*vec3(.63,1.,.63);
    }
    vec3 inv=1./mix(d,vec3(1e-7),lessThan(abs(d),vec3(1e-7)));
    vec3 a=(-r-o)*inv,b=(r-o)*inv;
    vec3 low=min(a,b),high=max(a,b);
    float start=max(nearT,max(low.x,max(low.y,low.z)));
    float end=min(farT,min(high.x,min(high.y,high.z)));
    if(end<=start)return vec4(0);
    // Bounds are relative to the ray origin. Static fires must retain their
    // phase through panes and reflections. Moving ones carry the field along.
    vec3 center=origin+fire.center;
    vec2 cell=vec2(scene.weatherOrigin&63)+scene.weatherOffset+center.xz;
    float phase=(fire.flags&DYNAMIC)!=0u?(actor?19.+r.x+2.*r.y:7.):
            cell.x+2.*cell.y+scene.cloudOrigin.z+center.y;
    float t=scene.weather.z;
    float radius=max(r.x,r.z);
    float footprint=2.*scene.upY.w*start/(float(scene.dims.y)*radius);
    int steps=!primary || footprint>.24?4:wick?7:footprint>.055?7:13;
    float stepSize=(end-start)/float(steps);
    vec3 stride=d*stepSize/r;
    vec3 p=(o+d*(start+.5*stepSize))/r;
    float optical=stepSize/radius*(wick?5.6:actor?2.4:5.1);
    vec4 result=vec4(0);
    for(int i=0;i<steps;i++,p+=stride) {
        float h=p.y*.5+.5;
        vec2 xz=p.xz;
        float edge=1.-smoothstep(.78,1.,dot(xz,xz));
        if(edge<=0.)continue;
        float heat;
        if(wick) {
            vec2 bend=vec2(noiseAt(vec3(phase,h*2.4-t*1.625,t*.75)),
                           noiseAt(vec3(phase+13.,h*3.-t*2.25,t*1.25)))-.5;
            float width=.78*(1.-h*h)*smoothstep(-.11,.22,h);
            float flicker=noiseAt(vec3(3.*xz+phase,4.*h-t*3.25))-.5;
            heat=1.69*(width-length(xz+bend*(.12+.70*h)))+.26*flicker;
        } else {
            vec2 q=xz+vec2(phase,-phase);
            float y=h*(actor?1.65:1.);
            vec2 wind=vec2(noiseAt(vec3(q,3.*y-t*2.5)),noiseAt(vec3(2.*q,2.*y-t*1.75+17.)))-.5;
            xz+=wind*(.07+h*.46);
            q+=wind*(.18+h*.51);
            float lift=noiseAt(vec3(3.*q,2.6*y-2.25*t))-.5;
            float curl=noiseAt(vec3(7.*q+1.5*lift,5.*y-4.*t+17.))-.5;
            float detail=noiseAt(vec3(15.*q+1.4*curl,11.*y-8.*t))-.5;
            float plume=1.03*lift+.48*curl+.21*detail;
            float fuel=actor?.78-.82*h:.77-h;
            heat=1.66*(fuel-.59*dot(xz,xz)+plume);
            // Thin incandescent folds around cooler pockets in the core.
            heat-=.28*smoothstep(.20,.42,abs(curl+.37*detail));
        }
        if(heat<=0.)continue;
        float density=smoothstep(.07,.46,heat)*edge*(1.-smoothstep(.83,1.,h));
        float alpha=1.-exp2(-optical*density);
        vec3 emission=flameColor(heat,(fire.flags&SOUL)!=0u,(fire.flags&COPPER)!=0u);
        result+=(1.-result.a)*alpha*vec4(emission,1.);
        if(result.a>.984)break;
    }
    // A torch is often less than one pixel wide at the end of the view.
    // Keep the flame visible until the last two blocks of its host mesh.
    float fade=kind==WICK && radius>=.1 && (fire.flags&DYNAMIC)==0u ? min(2.,.22*scene.forwardFar.w) : .22*scene.forwardFar.w;
    return result*(1.-smoothstep(scene.forwardFar.w-fade,scene.forwardFar.w,start));
}
