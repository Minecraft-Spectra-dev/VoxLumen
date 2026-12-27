// Position-only block entities project a layered sky. Rotate the ray in 3D
// between layers so the lookup stays continuous across adjacent blocks,
// the sides of a gateway and secondary rays with no screen-space UV.
vec3 endPortalSurface(uint starSlot,uint skySlot,vec3 ray) {
    vec2 uv=ray.xz*.48+ray.y*.16;
    vec3 background=vec3(.45,.34,.61);
    if(skySlot<64u)background=textureLod(sampler2D(images[nonuniformEXT(skySlot)],linearRepeat),uv,0.).rgb;
    vec3 color=background*background*vec3(.018,.129,.062);
    // Integer cycles in the wrapped game clock keep pause and time wrap seamless.
    float clockPhase=scene.weather.z/1024.;
    const mat3 turn=mat3(.6,.8,0.,-.48,.36,.8,.64,-.48,.6);
    if(starSlot>=64u) {
        // Reuse the procedural night sky if entity texture slots run out.
        float angle=2.*PI*clockPhase;
        ray.xz=mat2(cos(angle),sin(angle),-sin(angle),cos(angle))*ray.xz;
        return color+vec3(.26,.78,.96)*(stars(ray)+.7*stars(turn*ray));
    }
    for(int i=0;i<10;i++) {
        ray=turn*ray;
        float k=float(i);
        uv=ray.xy*(2.54-.21*k)+vec2(.331,.517)*k+vec2(float(i%3)-1.,2.+k)*clockPhase;
        vec3 star=textureLod(sampler2D(images[nonuniformEXT(starSlot)],linearRepeat),uv,0.).rgb;
        vec3 tint=mix(vec3(.08,.43,.47),vec3(.47,.74,1.),k/9.);
        color+=star*tint*(.44+.015*k*k);
    }
    return color;
}
