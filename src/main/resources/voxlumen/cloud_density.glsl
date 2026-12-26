layout(set=0,binding=10) uniform texture3D volume;
layout(set=0,binding=11) uniform sampler linearRepeat;

// Cubic lattice interpolation, one hardware-filtered sample per octave.
float noiseAt(vec3 p) {
    vec3 f=fract(p);
    vec3 coord=floor(p)+f*f*(3-2*f);
    return textureLod(sampler3D(volume,linearRepeat),(coord+.5)/64,0).r;
}
float densityAt(vec3 p,float octaves,float cover) {
    float h=p.y;
    if(h<=0 || h>=1) return 0;
    float envelope=smoothstep(0,.16,h)*(1-smoothstep(.34,1,h));
    vec3 q=vec3(p.x,h*1.38+12.3,p.z);
    float field=noiseAt(q);
    float amp=.58;
    for(int i=1;i<octaves;i++) {
        // Integer shear and permutation preserve the 64-cell period in both axes.
        q=vec3(q.z*2+q.x,q.x*2-q.z,q.y*2+q.x)+vec3(3.7,15.4,7.9);
        float shape=noiseAt(q);
        field+=amp*min(1.0,octaves-float(i))*(.22-abs(shape-.5));
        amp*=.61;
    }
    float edge=1.13-cover*1.08+.32*(1-envelope);
    return smoothstep(edge-.025,edge+.145,field)*envelope;
}
