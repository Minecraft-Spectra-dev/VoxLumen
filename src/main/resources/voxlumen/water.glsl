// Integer wave vectors keep the phase continuous across the CPU's 256-block wrap.
// A crest harmonic and horizontal displacement bend the shorter waves around swells.
const vec2 spectrum[16]=vec2[](
    vec2(3,13), vec2(-16,6), vec2(15,18), vec2(31,-5),
    vec2(-18,38), vec2(21,52), vec2(-75,13), vec2(87,57),
    vec2(22,-138), vec2(-147,113), vec2(207,143), vec2(-25,341),
    vec2(-409,-217), vec2(525,-338), vec2(314,784), vec2(-901,696));

vec3 waveNormal(vec3 p,vec3 n,vec3 ray,float distance) {
    if(scene.waves.w<=0 || abs(n.y)<.4) return n;
    float facing=max(.001,-dot(ray,n));
    vec2 uv=scene.waves.xy+p.xz*scene.waves.z;
    float footprint=2*scene.upY.w*distance*scene.waves.z/float(scene.dims.y);
    int count=8+4*int((scene.mode.z>>19)&3u);
    vec2 slope=vec2(0);
    float amplitude=.017;
    for(int i=0;i<min(16,count);i++) {
        vec2 k=spectrum[i]*(2*PI/256.0);
        float freq=length(k);
        vec2 axis=k/freq;
        float stretch=abs(dot(axis,ray.xz))/max(.055,facing);
        float bandwidth=footprint*freq*(1+stretch);
        float visible=1-smoothstep(.65,2.65,bandwidth);
        float t=dot(uv,k)+scene.phases[i>>2][i&3];
        float s=sin(t), c=cos(t);
        float derivative=c*(1+.62*s);
        slope+=axis*(amplitude*derivative*visible);
        uv-=axis*((.28/freq)*derivative*visible);
        amplitude*=.974;
    }
    slope*=scene.waves.w;
    // Ensure reflected rays leave the geometric surface even at grazing incidence.
    vec3 perturb=vec3(-slope.x,0,-slope.y)*sign(n.y);
    perturb-=n*dot(perturb,n);
    float falloff=min(1.0,.43*facing/max(.00001,dot(perturb,ray)));
    falloff=min(falloff,.32*inversesqrt(max(1e-8,dot(perturb,perturb))));
    return normalize(n+falloff*perturb);
}
