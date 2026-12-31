// AgX base look in Rec.2020. Fold the linear sRGB conversion into the inset.
// The outset operates before linearization, so the reverse transforms stay separate.
vec3 agx(vec3 x) {
    const mat3 inset=mat3(.54481475,.14041695,.08881042,
                          .37378740,.75413755,.17887176,
                          .08139786,.10544550,.73231782);
    const mat3 outset=mat3(1.12710058,-.14132976,-.14132976,
                           -.11060664,1.15782370,-.11060664,
                           -.01649394,-.01649394,1.25193641);
    const mat3 toRGB=mat3(1.660491,-.124550,-.018151,
                          -.587641,1.132900,-.100579,
                          -.072850,-.008350,1.118730);
    vec3 v=clamp((log2(max(inset*x,vec3(1e-10)))+12.47393)/16.5,0,1);
    // Polynomial approximation to the base sigmoid over the normalized log range.
    vec3 curve=((((((15.5*v-40.14)*v+31.96)*v-6.868)*v+.4298)*v+.1191)*v-.00232);
    return toRGB*pow(max(vec3(0),outset*curve),vec3(2.2));
}
// Share part of the shoulder between channels. Independent compression
// would turn bright foliage yellow and colored lamps white too quickly.
vec3 naturalFilm(vec3 x) {
    float y=luma(x);
    vec4 v=vec4(x,y);
    vec4 curve=v*(1.82*v+.215)/(v*(1.82*v+.77)+.176);
    vec3 chroma=x-y;
    float scale=curve.a/max(y,1e-6);
    float headroom=max(0.,1.-curve.a)/max(1e-6,max(chroma.r,max(chroma.g,chroma.b)));
    vec3 preserved=curve.a+chroma*min(scale,headroom);
    return mix(curve.rgb,preserved,.27+.28*smoothstep(.33,2.,y));
}
vec3 toneMap(vec3 x) {
    switch(int(scene.grading.x)) {
        case 1: return agx(x);
        case 2: return x/(1+x);
        case 3: return x;
        case 4: return naturalFilm(x);
        default: return x*(2.51*x+.03)/(x*(2.43*x+.59)+.14);
    }
}
// Rotate the two Rec.709 color differences around the neutral axis.
vec3 adjustChroma(vec3 t) {
    float y=luma(t);
    vec3 c=t-y;
    if(scene.color.x!=0) {
        vec2 uv=c.br/vec2(1.8556,1.5748);
        uv=uv*(1+scene.color.x)+vec2(-uv.y,uv.x)*scene.color.y;
        c.br=uv*vec2(1.8556,1.5748);
        c.g=-dot(c.rb,vec2(.2126,.0722))/.7152;
    }
    float hi=max(t.r,max(t.g,t.b)),lo=min(t.r,min(t.g,t.b));
    float gain=(1+scene.grading.w)*(1+scene.balance.w*lo/max(hi,1e-6));
    // Keep the hue when a rotated channel would leave the display gamut.
    float up=max(c.r,max(c.g,c.b)),down=-min(c.r,min(c.g,c.b));
    gain=min(gain,min((1-y)/max(up,1e-6),y/max(down,1e-6)));
    return clamp(y+c*gain,0,1);
}
vec3 cameraGlare(uvec2 p) {
    uvec2 size=glareSize();
    uint count=size.x*size.y;
    uint offset=glareBase()+count;
    // At the SSBO limit the precipitation layer takes precedence.
    if(offset+count>uint(layers.pixels.length())) return vec3(0);
    vec2 q=((vec2(p)+.5)*vec2(scene.dims.xy)/vec2(scene.dims.zw)-scene.jitter.xy)/8.-.5;
    q=clamp(q,vec2(0),vec2(size-1u));
    uvec2 a=uvec2(q),b=min(a+1u,size-1u);
    vec2 f=fract(q);
    uint row0=offset+size.x*a.y,row1=offset+size.x*b.y;
    uvec4 codes=uvec4(layers.pixels[row0+a.x],layers.pixels[row0+b.x],
                      layers.pixels[row1+a.x],layers.pixels[row1+b.x]);
    if(all(equal(codes,uvec4(0)))) return vec3(0);
    return mix(mix(unpackGlare(codes.x),unpackGlare(codes.y),f.x),
               mix(unpackGlare(codes.z),unpackGlare(codes.w),f.x),f.y);
}
// Both native and reconstructed HDR enter here. Minecraft draws the GUI afterwards.
vec3 displayColor(uvec2 p,vec3 linear) {
    if(lensFlare()>0. || bloomStrength()>0.) linear+=cameraGlare(p);
    // Blend precipitation after reconstruction, outside the diffuse history.
    if(scene.weather.w>0.) {
        vec4 drop=unpackUnorm4x8(layers.pixels[p.y*scene.dims.z+p.x]);
        linear=mix(linear,4.*drop.rgb*drop.rgb,drop.a);
    }
    float gain=BASE_GAIN*(1+scene.grading.y);
    if(exposureMode()!=0u) gain*=exposureGain();
    vec3 x=clamp(linear,vec3(0),vec3(64))*gain;
    x*=1+scene.balance.rgb;
    if(scene.color.z!=0 || scene.color.w!=0) {
        float y=luma(x);
        float ev=scene.color.z*(1-smoothstep(0,.30,y))+scene.color.w*smoothstep(.28,1.6,y);
        x*=exp2(ev);
    }
    vec3 t=clamp(toneMap(x),0,1);
    if(scene.grading.z!=0) {
        // Slope about middle gray with continuous black and white end points.
        float pivot=.18;
        vec3 low=pivot*pow(t/pivot,vec3(1+scene.grading.z));
        vec3 high=1-(1-pivot)*pow((1-t)/(1-pivot),vec3(1+scene.grading.z));
        t=mix(low,high,greaterThan(t,vec3(pivot)));
    }
    if(scene.color.x!=0 || scene.balance.w!=0) t=adjustChroma(t);
    else if(scene.grading.w!=0) t=clamp(t+(t-vec3(luma(t)))*scene.grading.w,0,1);
    vec3 rgb=mix(12.92*t,1.055*pow(t,vec3(1.0/2.4))-.055,greaterThan(t,vec3(.0031308)));
    float dither=fract(52.982*(fract(dot(vec2(p),vec2(.06711056,.00583715)))))-.5;
    rgb+=dither/255;
    return rgb;
}
uint displayPixel(uvec2 p,vec3 linear) {
    return packUnorm4x8(vec4(displayColor(p,linear),1));
}
