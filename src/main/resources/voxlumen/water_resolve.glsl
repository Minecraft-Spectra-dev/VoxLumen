// Reconstruct only the single-scattering term. Keep it out of diffuse history.
vec3 waterScattering(ivec2 p,float len,float throughput){
    vec2 q=(vec2(p)-float(REDUCTION/2))/float(REDUCTION);
    ivec2 a=ivec2(floor(q));vec2 f=fract(q);
    vec3 sum=vec3(0);float total=0;
    for(int i=0;i<4;i++){
        ivec2 offset=ivec2(i&1,i>>1);
        ivec2 xy=clamp(a+offset,ivec2(0),volumeSize()-1);
        vec4 light=uintBitsToFloat(sea.paths[pathIndex(xy)]);
        vec2 w=mix(1.-f,f,vec2(offset));
        float weight=w.x*w.y/(1.+21.*abs(light.w-len)/(.1+len));
        sum+=weight*light.rgb;
        total+=weight;
    }
    return sum*throughput/max(.05,total);
}
uvec4 resolveWater(ivec2 p,uvec4 g){
    float len=float(min(g.w&16383u,WET_SCATTER_LIMIT))/512.;
    float throughput=float((g.w>>14)&255u)/255.;
    if(len<.01 || throughput<=0.)return g;
    vec2 pair=unpackHalf2x16(g.y);
    vec3 rgb=vec3(unpackHalf2x16(g.x),pair.x)+waterScattering(p,len,throughput);
    return uvec4(packHalf2x16(rgb.rg),packHalf2x16(vec2(rgb.b,pair.y)),g.zw);
}
